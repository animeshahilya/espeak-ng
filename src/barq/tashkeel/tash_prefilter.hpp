#pragma once

#include "bit_fst.hpp"
#include "format.hpp"

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace tashkeel {

namespace detail {

inline bool pf_read_u8(const uint8_t* src, size_t src_len, size_t& pos, uint8_t& out) {
    if (pos >= src_len) return false;
    out = src[pos++];
    return true;
}

inline bool pf_read_u32(const uint8_t* src, size_t src_len, size_t& pos, uint32_t& out) {
    if (pos > src_len || src_len - pos < 4) return false;
    std::memcpy(&out, src + pos, 4);
    pos += 4;
    return true;
}

inline bool pf_take_span(const uint8_t* src, size_t src_len, size_t& pos, size_t bytes, const uint8_t*& ptr) {
    if (pos > src_len || src_len - pos < bytes) return false;
    ptr = src + pos;
    pos += bytes;
    return true;
}

inline bool pf_build_popcnt_superblocks(
    const uint8_t* bits_bytes, uint32_t bw, uint32_t sb, uint8_t* out_super, size_t sb_bytes) {
    if (static_cast<size_t>(sb) * 4u > sb_bytes) return false;
    uint32_t sum = 0;
    for (uint32_t s = 0; s < sb; ++s) {
        std::memcpy(out_super + static_cast<size_t>(s) * 4u, &sum, 4);
        const uint32_t w0 = s << 2;
        const uint32_t w1 = std::min<uint32_t>(w0 + 4u, bw);
        for (uint32_t w = w0; w < w1; ++w) {
            uint64_t word = 0;
            std::memcpy(&word, bits_bytes + static_cast<size_t>(w) * 8u, 8);
            sum += portable_popcnt64(word);
        }
    }
    const size_t used = static_cast<size_t>(sb) * 4u;
    if (sb_bytes > used) {
        std::memset(out_super + used, 0, sb_bytes - used);
    }
    return true;
}

} // namespace detail

enum TashPrefilterChunkKind : uint8_t {
    TPF_RAW         = 0,
    TPF_WORD_META   = 1,
    TPF_CANDS_V5    = 2,
    TPF_FST_V5      = 3,
    TPF_CORE_BG     = 4,
    TPF_STRIDE_SOA  = 5,
    TPF_VALENCY_V7   = 6,
    TPF_SPARSE_U16   = 7,
    TPF_CANDS_V5_REP    = 8,
    TPF_CORE_BG_32      = 9,
    TPF_WORD_META_3B    = 10,
    TPF_VALENCY_DICT    = 11,
    TPF_CORE_BG_32B     = 12,
    TPF_SPARSE_W2R      = 13,
    TPF_CANDS_V5_REP_LP = 14,
    TPF_CANDS_V5_REP_LP_SLICE = 15,
    TPF_CORE_BG_8B      = 16,
};

// Reconstructs the exact uncompressed .tash binary image from a TPF2 pre-filtered stream.
// Lossless and deterministic: sha256/crc32 of reconstructed buffer matches original bit-for-bit.
inline bool unfilter_tash_image(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len) {
    if (!src || !dst || src_len < 12) return false;
    size_t pos = 0;
    uint32_t magic = 0, raw_size = 0, num_chunks = 0;
    if (!detail::pf_read_u32(src, src_len, pos, magic) ||
        !detail::pf_read_u32(src, src_len, pos, raw_size) ||
        !detail::pf_read_u32(src, src_len, pos, num_chunks)) {
        return false;
    }
    if (magic != TASH_PF_MAGIC || raw_size != dst_len) return false;

    std::vector<uint32_t> bucket_off;

    for (uint32_t ci = 0; ci < num_chunks; ++ci) {
        uint8_t kind = 0;
        uint32_t out_off = 0, out_len = 0;
        if (!detail::pf_read_u8(src, src_len, pos, kind) ||
            !detail::pf_read_u32(src, src_len, pos, out_off) ||
            !detail::pf_read_u32(src, src_len, pos, out_len)) {
            return false;
        }
        if (out_off > dst_len || out_len > dst_len - out_off) return false;
        uint8_t* out = dst + out_off;

        switch (kind) {
            case TPF_RAW: {
                const uint8_t* p = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, out_len, p)) return false;
                if (out_len > 0) std::memcpy(out, p, out_len);
                break;
            }
            case TPF_WORD_META: {
                uint32_t count = 0;
                if (!detail::pf_read_u32(src, src_len, pos, count)) return false;
                if (static_cast<uint64_t>(count) * 6u != out_len) return false;
                const uint8_t* cc = nullptr;
                const uint8_t* wl = nullptr;
                const uint8_t* rf = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, count, cc) ||
                    !detail::pf_take_span(src, src_len, pos, count, wl) ||
                    !detail::pf_take_span(src, src_len, pos, count, rf)) {
                    return false;
                }
                uint32_t acc = 0;
                for (uint32_t i = 0; i < count; ++i) {
                    uint8_t* row = out + static_cast<size_t>(i) * 6u;
                    row[0] = static_cast<uint8_t>(acc & 0xFFu);
                    row[1] = static_cast<uint8_t>((acc >> 8) & 0xFFu);
                    row[2] = static_cast<uint8_t>((acc >> 16) & 0xFFu);
                    row[3] = cc[i];
                    row[4] = wl[i];
                    row[5] = rf[i];
                    acc += cc[i];
                }
                break;
            }
            case TPF_CANDS_V5: {
                uint32_t count = 0;
                if (!detail::pf_read_u32(src, src_len, pos, count)) return false;
                if (static_cast<uint64_t>(count) * 5u != out_len) return false;
                const uint8_t* b0 = nullptr;
                const uint8_t* b1 = nullptr;
                const uint8_t* co2 = nullptr;
                const uint8_t* ef = nullptr;
                const uint8_t* lp0 = nullptr;
                const uint8_t* lp1 = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, count, b0) ||
                    !detail::pf_take_span(src, src_len, pos, count, b1) ||
                    !detail::pf_take_span(src, src_len, pos, count, co2) ||
                    !detail::pf_take_span(src, src_len, pos, count, ef) ||
                    !detail::pf_take_span(src, src_len, pos, count, lp0) ||
                    !detail::pf_take_span(src, src_len, pos, count, lp1)) {
                    return false;
                }
                for (uint32_t i = 0; i < count; ++i) {
                    uint8_t* row = out + static_cast<size_t>(i) * 5u;
                    row[0] = b0[i];
                    row[1] = b1[i];
                    row[2] = static_cast<uint8_t>((co2[i] & 0x0Fu) | ((ef[i] & 0x0Fu) << 4));
                    row[3] = static_cast<uint8_t>((ef[i] >> 4) | ((lp0[i] & 0x0Fu) << 4));
                    row[4] = static_cast<uint8_t>((lp0[i] >> 4) | ((lp1[i] & 0x0Fu) << 4));
                }
                break;
            }
            case TPF_FST_V5: {
                if (out_len < sizeof(FstV5Header)) return false;
                const uint8_t* hdr_p = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, sizeof(FstV5Header), hdr_p)) return false;
                FstV5Header fh{};
                std::memcpy(&fh, hdr_p, sizeof(FstV5Header));
                const uint64_t bw_b = static_cast<uint64_t>(fh.bitmap_words) * 8u;
                const uint64_t sb_b = ((static_cast<uint64_t>(fh.super_blocks) * 4u) + 7u) & ~uint64_t(7u);
                const uint64_t in_b = static_cast<uint64_t>(fh.num_internal) * 8u;
                const uint64_t hdr_off = (sizeof(FstV5Header) + 7u) & ~size_t(7u);
                if (hdr_off + 2u * bw_b + 2u * sb_b + in_b + fh.tails_bytes != out_len) return false;

                const uint8_t* is_term_b = nullptr;
                const uint8_t* has_ch_b = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, static_cast<size_t>(bw_b), is_term_b) ||
                    !detail::pf_take_span(src, src_len, pos, static_cast<size_t>(bw_b), has_ch_b)) {
                    return false;
                }
                const uint32_t ni = fh.num_internal;
                const uint8_t* pl[9]{};
                for (int k = 0; k < 9; ++k) {
                    if (!detail::pf_take_span(src, src_len, pos, ni, pl[k])) return false;
                }
                const uint8_t* tails_p = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, fh.tails_bytes, tails_p)) return false;

                std::memcpy(out, hdr_p, sizeof(FstV5Header));
                if (hdr_off > sizeof(FstV5Header)) {
                    std::memset(out + sizeof(FstV5Header), 0, hdr_off - sizeof(FstV5Header));
                }
                size_t woff = hdr_off;
                if (bw_b > 0) std::memcpy(out + woff, is_term_b, static_cast<size_t>(bw_b));
                woff += static_cast<size_t>(bw_b);
                if (!detail::pf_build_popcnt_superblocks(is_term_b, fh.bitmap_words, fh.super_blocks,
                                                         out + woff, static_cast<size_t>(sb_b))) {
                    return false;
                }
                woff += static_cast<size_t>(sb_b);
                if (bw_b > 0) std::memcpy(out + woff, has_ch_b, static_cast<size_t>(bw_b));
                woff += static_cast<size_t>(bw_b);
                if (!detail::pf_build_popcnt_superblocks(has_ch_b, fh.bitmap_words, fh.super_blocks,
                                                         out + woff, static_cast<size_t>(sb_b))) {
                    return false;
                }
                woff += static_cast<size_t>(sb_b);

                uint32_t prev_fc = 0;
                uint32_t prev_to = 0;
                for (uint32_t i = 0; i < ni; ++i) {
                    const uint64_t mask = static_cast<uint64_t>(pl[0][i]) |
                                          (static_cast<uint64_t>(pl[1][i]) << 8) |
                                          (static_cast<uint64_t>(pl[2][i]) << 16) |
                                          (static_cast<uint64_t>(pl[3][i]) << 24) |
                                          (static_cast<uint64_t>(pl[4][i] & 0x3Fu) << 32);
                    const uint32_t d = static_cast<uint32_t>(pl[5][i]) |
                                       (static_cast<uint32_t>(pl[6][i]) << 8) |
                                       (static_cast<uint32_t>(pl[7][i]) << 16) |
                                       (static_cast<uint32_t>(pl[8][i] & 0x03u) << 24);
                    uint32_t hi = 0;
                    if (mask != 0) {
                        prev_fc = (prev_fc + d) & 0x3FFFFFFu;
                        hi = prev_fc;
                    } else {
                        prev_to = (prev_to + d) & 0x3FFFFFFu;
                        hi = prev_to;
                    }
                    const uint64_t node = mask | (static_cast<uint64_t>(hi) << 38);
                    std::memcpy(out + woff + static_cast<size_t>(i) * 8u, &node, 8);
                }
                woff += static_cast<size_t>(in_b);
                if (fh.tails_bytes > 0) std::memcpy(out + woff, tails_p, fh.tails_bytes);
                break;
            }
            case TPF_CORE_BG: {
                uint32_t nb = 0, ne = 0;
                if (!detail::pf_read_u32(src, src_len, pos, nb) ||
                    !detail::pf_read_u32(src, src_len, pos, ne)) {
                    return false;
                }
                const uint64_t expected_len = 8ull + (static_cast<uint64_t>(nb) + 1u) * 4u + static_cast<uint64_t>(ne) * 14u;
                if (expected_len != out_len) return false;
                const uint8_t* b_cnts = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, nb, b_cnts)) return false;
                const uint8_t* pl[14]{};
                for (int k = 0; k < 14; ++k) {
                    if (!detail::pf_take_span(src, src_len, pos, ne, pl[k])) return false;
                }
                std::memcpy(out, &nb, 4);
                std::memcpy(out + 4, &ne, 4);
                bucket_off.resize(static_cast<size_t>(nb) + 1u);
                uint32_t acc = 0;
                for (uint32_t bi = 0; bi < nb; ++bi) {
                    bucket_off[bi] = acc;
                    acc += b_cnts[bi];
                }
                bucket_off[nb] = acc;
                if (acc != ne) return false;
                std::memcpy(out + 8, bucket_off.data(), (static_cast<size_t>(nb) + 1u) * 4u);
                uint8_t* entries = out + 8u + (static_cast<size_t>(nb) + 1u) * 4u;
                for (uint32_t bi = 0; bi < nb; ++bi) {
                    uint64_t prev_k = 0;
                    const uint32_t s = bucket_off[bi];
                    const uint32_t e = bucket_off[bi + 1];
                    for (uint32_t ei = s; ei < e; ++ei) {
                        const uint64_t dk = static_cast<uint64_t>(pl[0][ei]) |
                                            (static_cast<uint64_t>(pl[1][ei]) << 8) |
                                            (static_cast<uint64_t>(pl[2][ei]) << 16) |
                                            (static_cast<uint64_t>(pl[3][ei]) << 24) |
                                            (static_cast<uint64_t>(pl[4][ei]) << 32) |
                                            (static_cast<uint64_t>(pl[5][ei]) << 40);
                        prev_k = (prev_k + dk) & 0xFFFFFFFFFFFFULL;
                        uint8_t* row = entries + static_cast<size_t>(ei) * 14u;
                        for (int b = 0; b < 6; ++b) row[b] = static_cast<uint8_t>((prev_k >> (b * 8)) & 0xFFu);
                        for (int f = 0; f < 8; ++f) row[6 + f] = pl[6 + f][ei];
                    }
                }
                break;
            }
            case TPF_STRIDE_SOA: {
                uint8_t stride = 0;
                uint32_t count = 0;
                if (!detail::pf_read_u8(src, src_len, pos, stride) ||
                    !detail::pf_read_u32(src, src_len, pos, count)) {
                    return false;
                }
                if (stride == 0 || stride > 32 || static_cast<uint64_t>(count) * stride != out_len) return false;
                const uint8_t* pl[32]{};
                for (uint8_t k = 0; k < stride; ++k) {
                    if (!detail::pf_take_span(src, src_len, pos, count, pl[k])) return false;
                }
                if (stride == 2) {
                    const uint8_t* p0 = pl[0];
                    const uint8_t* p1 = pl[1];
                    for (uint32_t i = 0; i < count; ++i) {
                        out[static_cast<size_t>(i) * 2u + 0u] = p0[i];
                        out[static_cast<size_t>(i) * 2u + 1u] = p1[i];
                    }
                } else if (stride == 4) {
                    const uint8_t* p0 = pl[0];
                    const uint8_t* p1 = pl[1];
                    const uint8_t* p2 = pl[2];
                    const uint8_t* p3 = pl[3];
                    for (uint32_t i = 0; i < count; ++i) {
                        const size_t base_i = static_cast<size_t>(i) * 4u;
                        out[base_i + 0u] = p0[i];
                        out[base_i + 1u] = p1[i];
                        out[base_i + 2u] = p2[i];
                        out[base_i + 3u] = p3[i];
                    }
                } else {
                    for (uint32_t i = 0; i < count; ++i) {
                        uint8_t* row = out + static_cast<size_t>(i) * stride;
                        for (uint8_t k = 0; k < stride; ++k) row[k] = pl[k][i];
                    }
                }
                break;
            }
            case TPF_VALENCY_V7: {
                if (out_len < sizeof(CompactValencyHeader)) return false;
                const uint8_t* hdr_p = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, sizeof(CompactValencyHeader), hdr_p)) return false;
                CompactValencyHeader vh{};
                std::memcpy(&vh, hdr_p, sizeof(CompactValencyHeader));
                const uint64_t bw_b = static_cast<uint64_t>(vh.bitmap_words) * 8u;
                const uint64_t sb_b = ((static_cast<uint64_t>(vh.super_blocks) * 4u) + 7u) & ~uint64_t(7u);
                const uint64_t hdr_off = sizeof(CompactValencyHeader);
                if (hdr_off + bw_b + sb_b > out_len) return false;
                const size_t rem_bytes = out_len - static_cast<size_t>(hdr_off + bw_b + sb_b);
                const uint8_t* bits_p = nullptr;
                const uint8_t* rem_p = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, static_cast<size_t>(bw_b), bits_p) ||
                    !detail::pf_take_span(src, src_len, pos, rem_bytes, rem_p)) {
                    return false;
                }
                std::memcpy(out, hdr_p, hdr_off);
                if (bw_b > 0) std::memcpy(out + hdr_off, bits_p, static_cast<size_t>(bw_b));
                if (!detail::pf_build_popcnt_superblocks(bits_p, vh.bitmap_words, vh.super_blocks,
                                                         out + hdr_off + bw_b, static_cast<size_t>(sb_b))) {
                    return false;
                }
                if (rem_bytes > 0) std::memcpy(out + hdr_off + bw_b + sb_b, rem_p, rem_bytes);
                break;
            }
            case TPF_SPARSE_U16: {
                uint32_t count = 0, nnz = 0, vbytes = 0;
                if (!detail::pf_read_u32(src, src_len, pos, count) ||
                    !detail::pf_read_u32(src, src_len, pos, nnz) ||
                    !detail::pf_read_u32(src, src_len, pos, vbytes)) {
                    return false;
                }
                if (static_cast<uint64_t>(count) * 2u != out_len || nnz > count) return false;
                const uint8_t* vp = nullptr;
                const uint8_t* r_lo = nullptr;
                const uint8_t* r_hi = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, vbytes, vp) ||
                    !detail::pf_take_span(src, src_len, pos, nnz, r_lo) ||
                    !detail::pf_take_span(src, src_len, pos, nnz, r_hi)) {
                    return false;
                }
                if (out_len > 0) std::memset(out, 0, out_len);
                uint32_t vpos = 0;
                uint32_t idx = 0;
                for (uint32_t j = 0; j < nnz; ++j) {
                    uint32_t d = 0;
                    uint32_t shift = 0;
                    while (true) {
                        if (vpos >= vbytes || shift >= 32) return false;
                        const uint8_t byte = vp[vpos++];
                        d |= static_cast<uint32_t>(byte & 0x7Fu) << shift;
                        if ((byte & 0x80u) == 0) break;
                        shift += 7;
                    }
                    if (d >= count || idx >= count - d) return false;
                    idx += d;
                    out[static_cast<size_t>(idx) * 2u + 0u] = r_lo[j];
                    out[static_cast<size_t>(idx) * 2u + 1u] = r_hi[j];
                }
                if (vpos != vbytes) return false;
                break;
            }
            case TPF_CANDS_V5_REP: {
                uint32_t count = 0, uniq_count = 0;
                if (!detail::pf_read_u32(src, src_len, pos, count) ||
                    !detail::pf_read_u32(src, src_len, pos, uniq_count)) {
                    return false;
                }
                if (static_cast<uint64_t>(count) * 5u != out_len || uniq_count > count) return false;
                const size_t rep_bytes = (static_cast<size_t>(count) + 7u) >> 3;
                const uint8_t* rep_bits = nullptr;
                const uint8_t* u_b0 = nullptr;
                const uint8_t* u_b1 = nullptr;
                const uint8_t* u_co2 = nullptr;
                const uint8_t* ef = nullptr;
                const uint8_t* lp0 = nullptr;
                const uint8_t* lp1 = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, rep_bytes, rep_bits) ||
                    !detail::pf_take_span(src, src_len, pos, uniq_count, u_b0) ||
                    !detail::pf_take_span(src, src_len, pos, uniq_count, u_b1) ||
                    !detail::pf_take_span(src, src_len, pos, uniq_count, u_co2) ||
                    !detail::pf_take_span(src, src_len, pos, count, ef) ||
                    !detail::pf_take_span(src, src_len, pos, count, lp0) ||
                    !detail::pf_take_span(src, src_len, pos, count, lp1)) {
                    return false;
                }
                uint8_t pb0 = 0, pb1 = 0, pco2 = 0;
                uint32_t ui = 0;
                for (uint32_t i = 0; i < count; ++i) {
                    const bool is_rep = ((rep_bits[i >> 3] >> (i & 7u)) & 1u) != 0;
                    if (is_rep) {
                        if (i == 0) return false;
                    } else {
                        if (ui >= uniq_count) return false;
                        pb0 = u_b0[ui];
                        pb1 = u_b1[ui];
                        pco2 = u_co2[ui];
                        ++ui;
                    }
                    uint8_t* row = out + static_cast<size_t>(i) * 5u;
                    row[0] = pb0;
                    row[1] = pb1;
                    row[2] = static_cast<uint8_t>((pco2 & 0x0Fu) | ((ef[i] & 0x0Fu) << 4));
                    row[3] = static_cast<uint8_t>((ef[i] >> 4) | ((lp0[i] & 0x0Fu) << 4));
                    row[4] = static_cast<uint8_t>((lp0[i] >> 4) | ((lp1[i] & 0x0Fu) << 4));
                }
                if (ui != uniq_count) return false;
                break;
            }
            case TPF_CORE_BG_32: {
                uint32_t nb = 0, ne = 0, n_alt = 0;
                if (!detail::pf_read_u32(src, src_len, pos, nb) ||
                    !detail::pf_read_u32(src, src_len, pos, ne) ||
                    !detail::pf_read_u32(src, src_len, pos, n_alt)) {
                    return false;
                }
                if (n_alt > ne) return false;
                const uint64_t expected_len = 8ull + (static_cast<uint64_t>(nb) + 1u) * 4u + static_cast<uint64_t>(ne) * 12u;
                if (expected_len != out_len) return false;
                const size_t alt_bits_bytes = (static_cast<size_t>(ne) + 7u) >> 3;
                const uint8_t* b_cnts = nullptr;
                const uint8_t* dk[4]{};
                const uint8_t* bch0 = nullptr;
                const uint8_t* bch1 = nullptr;
                const uint8_t* bb0 = nullptr;
                const uint8_t* bb1 = nullptr;
                const uint8_t* has_alt_bits = nullptr;
                const uint8_t* ach0 = nullptr;
                const uint8_t* ach1 = nullptr;
                const uint8_t* ab0 = nullptr;
                const uint8_t* ab1 = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, nb, b_cnts) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[0]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[1]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[2]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[3]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bch0) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bch1) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bb0) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bb1) ||
                    !detail::pf_take_span(src, src_len, pos, alt_bits_bytes, has_alt_bits) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ach0) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ach1) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ab0) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ab1)) {
                    return false;
                }
                std::memcpy(out, &nb, 4);
                std::memcpy(out + 4, &ne, 4);
                bucket_off.resize(static_cast<size_t>(nb) + 1u);
                uint32_t acc = 0;
                for (uint32_t bi = 0; bi < nb; ++bi) {
                    bucket_off[bi] = acc;
                    acc += b_cnts[bi];
                }
                bucket_off[nb] = acc;
                if (acc != ne) return false;
                std::memcpy(out + 8, bucket_off.data(), (static_cast<size_t>(nb) + 1u) * 4u);
                uint8_t* entries = out + 8u + (static_cast<size_t>(nb) + 1u) * 4u;
                uint32_t ai = 0;
                for (uint32_t bi = 0; bi < nb; ++bi) {
                    uint32_t prev_k = 0;
                    const uint32_t s = bucket_off[bi];
                    const uint32_t e = bucket_off[bi + 1];
                    for (uint32_t ei = s; ei < e; ++ei) {
                        const uint32_t dk_v = static_cast<uint32_t>(dk[0][ei]) |
                                              (static_cast<uint32_t>(dk[1][ei]) << 8) |
                                              (static_cast<uint32_t>(dk[2][ei]) << 16) |
                                              (static_cast<uint32_t>(dk[3][ei]) << 24);
                        prev_k += dk_v;
                        uint8_t* row = entries + static_cast<size_t>(ei) * 12u;
                        std::memcpy(row, &prev_k, 4);
                        row[4] = bch0[ei];
                        row[5] = bch1[ei];
                        if (((has_alt_bits[ei >> 3] >> (ei & 7u)) & 1u) != 0) {
                            if (ai >= n_alt) return false;
                            row[6] = ach0[ai];
                            row[7] = ach1[ai];
                            row[8] = bb0[ei];
                            row[9] = bb1[ei];
                            row[10] = ab0[ai];
                            row[11] = ab1[ai];
                            ++ai;
                        } else {
                            row[6] = 0;
                            row[7] = 0;
                            row[8] = bb0[ei];
                            row[9] = bb1[ei];
                            row[10] = 0;
                            row[11] = 0;
                        }
                    }
                }
                if (ai != n_alt) return false;
                break;
            }
            case TPF_WORD_META_3B: {
                uint32_t count = 0;
                if (!detail::pf_read_u32(src, src_len, pos, count)) return false;
                const uint64_t num_blocks = (static_cast<uint64_t>(count) + 31u) >> 5;
                const uint64_t base_bytes = ((num_blocks * 4u) + 7u) & ~7ull;
                if (base_bytes + static_cast<uint64_t>(count) * 3u != out_len) return false;
                const uint8_t* cc = nullptr;
                const uint8_t* wl = nullptr;
                const uint8_t* rf = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, count, cc) ||
                    !detail::pf_take_span(src, src_len, pos, count, wl) ||
                    !detail::pf_take_span(src, src_len, pos, count, rf)) {
                    return false;
                }
                if (base_bytes > num_blocks * 4u) {
                    std::memset(out + static_cast<size_t>(num_blocks * 4u), 0,
                                static_cast<size_t>(base_bytes - num_blocks * 4u));
                }
                uint8_t* entries = out + static_cast<size_t>(base_bytes);
                uint32_t acc = 0;
                uint32_t blk_base = 0;
                for (uint32_t i = 0; i < count; ++i) {
                    const uint8_t cci = cc[i];
                    const uint8_t wli = wl[i];
                    if (cci < 1u || cci > 8u || wli > 31u) return false;
                    if ((i & 31u) == 0u) {
                        blk_base = acc;
                        std::memcpy(out + static_cast<size_t>(i >> 5) * 4u, &blk_base, 4);
                    }
                    const uint32_t loc = acc - blk_base;
                    if (loc > 255u) return false;
                    uint8_t* row = entries + static_cast<size_t>(i) * 3u;
                    row[0] = static_cast<uint8_t>(loc);
                    row[1] = static_cast<uint8_t>((wli & 0x1Fu) | static_cast<uint8_t>((cci - 1u) << 5));
                    row[2] = rf[i];
                    acc += cci;
                }
                break;
            }
            case TPF_VALENCY_DICT: {
                if (out_len < sizeof(CompactValencyDictHeader)) return false;
                const uint8_t* hdr_p = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, sizeof(CompactValencyDictHeader), hdr_p)) return false;
                CompactValencyDictHeader vh{};
                std::memcpy(&vh, hdr_p, sizeof(CompactValencyDictHeader));
                if (vh.dict_size == 0 || vh.dict_size > 65536u) return false;
                const uint64_t hdr_off = sizeof(CompactValencyDictHeader);
                const uint64_t bw_b = static_cast<uint64_t>(vh.bitmap_words) * 8u;
                const uint64_t sb_b = ((static_cast<uint64_t>(vh.super_blocks) * 4u) + 7u) & ~7ull;
                const uint64_t dict_b = static_cast<uint64_t>(vh.dict_size) * 4u;
                const uint64_t idx_b = static_cast<uint64_t>(vh.num_nonzero) * 2u;
                if (hdr_off + bw_b + sb_b + dict_b + idx_b != out_len) return false;
                const uint8_t* bits_p = nullptr;
                const uint8_t* dp[4]{};
                const uint8_t* idx_lo = nullptr;
                const uint8_t* idx_hi = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, static_cast<size_t>(bw_b), bits_p) ||
                    !detail::pf_take_span(src, src_len, pos, vh.dict_size, dp[0]) ||
                    !detail::pf_take_span(src, src_len, pos, vh.dict_size, dp[1]) ||
                    !detail::pf_take_span(src, src_len, pos, vh.dict_size, dp[2]) ||
                    !detail::pf_take_span(src, src_len, pos, vh.dict_size, dp[3]) ||
                    !detail::pf_take_span(src, src_len, pos, vh.num_nonzero, idx_lo) ||
                    !detail::pf_take_span(src, src_len, pos, vh.num_nonzero, idx_hi)) {
                    return false;
                }
                std::memcpy(out, hdr_p, static_cast<size_t>(hdr_off));
                size_t woff = static_cast<size_t>(hdr_off);
                if (bw_b > 0) std::memcpy(out + woff, bits_p, static_cast<size_t>(bw_b));
                woff += static_cast<size_t>(bw_b);
                if (!detail::pf_build_popcnt_superblocks(bits_p, vh.bitmap_words, vh.super_blocks,
                                                         out + woff, static_cast<size_t>(sb_b))) {
                    return false;
                }
                woff += static_cast<size_t>(sb_b);
                for (uint32_t i = 0; i < vh.dict_size; ++i) {
                    uint8_t* row = out + woff + static_cast<size_t>(i) * 4u;
                    row[0] = dp[0][i];
                    row[1] = dp[1][i];
                    row[2] = dp[2][i];
                    row[3] = dp[3][i];
                }
                woff += static_cast<size_t>(dict_b);
                for (uint32_t i = 0; i < vh.num_nonzero; ++i) {
                    out[woff + static_cast<size_t>(i) * 2u + 0u] = idx_lo[i];
                    out[woff + static_cast<size_t>(i) * 2u + 1u] = idx_hi[i];
                }
                break;
            }
            case TPF_CORE_BG_32B: {
                uint32_t nb = 0, ne = 0, n_alt = 0;
                if (!detail::pf_read_u32(src, src_len, pos, nb) ||
                    !detail::pf_read_u32(src, src_len, pos, ne) ||
                    !detail::pf_read_u32(src, src_len, pos, n_alt)) {
                    return false;
                }
                if (nb == 0 || (nb & 63u) != 0u || n_alt > ne) return false;
                const uint64_t s_bytes = (static_cast<uint64_t>(nb >> 6) + 1u) * 4u;
                const uint64_t l_bytes = (static_cast<uint64_t>(nb) + 1u + 3u) & ~3ull;
                const uint64_t expected_len = 8ull + s_bytes + l_bytes + static_cast<uint64_t>(ne) * 12u;
                if (expected_len != out_len) return false;
                const size_t alt_bits_bytes = (static_cast<size_t>(ne) + 7u) >> 3;
                const uint8_t* b_cnts = nullptr;
                const uint8_t* dk[4]{};
                const uint8_t* bch0 = nullptr;
                const uint8_t* bch1 = nullptr;
                const uint8_t* bb0 = nullptr;
                const uint8_t* bb1 = nullptr;
                const uint8_t* has_alt_bits = nullptr;
                const uint8_t* ach0 = nullptr;
                const uint8_t* ach1 = nullptr;
                const uint8_t* ab0 = nullptr;
                const uint8_t* ab1 = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, nb, b_cnts) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[0]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[1]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[2]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[3]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bch0) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bch1) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bb0) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bb1) ||
                    !detail::pf_take_span(src, src_len, pos, alt_bits_bytes, has_alt_bits) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ach0) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ach1) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ab0) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ab1)) {
                    return false;
                }
                std::memcpy(out, &nb, 4);
                std::memcpy(out + 4, &ne, 4);
                bucket_off.resize(static_cast<size_t>(nb) + 1u);
                uint32_t acc = 0;
                for (uint32_t bi = 0; bi < nb; ++bi) {
                    bucket_off[bi] = acc;
                    acc += b_cnts[bi];
                }
                bucket_off[nb] = acc;
                if (acc != ne) return false;
                uint8_t* super_out = out + 8u;
                uint8_t* loc_out = super_out + static_cast<size_t>(s_bytes);
                std::memset(loc_out, 0, static_cast<size_t>(l_bytes));
                uint32_t cur_sup = 0;
                for (uint32_t bi = 0; bi <= nb; ++bi) {
                    if ((bi & 63u) == 0u) {
                        cur_sup = bucket_off[bi];
                        std::memcpy(super_out + static_cast<size_t>(bi >> 6) * 4u, &cur_sup, 4);
                    }
                    const uint32_t dloc = bucket_off[bi] - cur_sup;
                    if (dloc > 255u) return false;
                    loc_out[bi] = static_cast<uint8_t>(dloc);
                }
                uint8_t* entries = loc_out + static_cast<size_t>(l_bytes);
                uint32_t ai = 0;
                for (uint32_t bi = 0; bi < nb; ++bi) {
                    uint32_t prev_k = 0;
                    const uint32_t s = bucket_off[bi];
                    const uint32_t e = bucket_off[bi + 1];
                    for (uint32_t ei = s; ei < e; ++ei) {
                        const uint32_t dk_v = static_cast<uint32_t>(dk[0][ei]) |
                                              (static_cast<uint32_t>(dk[1][ei]) << 8) |
                                              (static_cast<uint32_t>(dk[2][ei]) << 16) |
                                              (static_cast<uint32_t>(dk[3][ei]) << 24);
                        prev_k += dk_v;
                        uint8_t* row = entries + static_cast<size_t>(ei) * 12u;
                        std::memcpy(row, &prev_k, 4);
                        row[4] = bch0[ei];
                        row[5] = bch1[ei];
                        if (((has_alt_bits[ei >> 3] >> (ei & 7u)) & 1u) != 0) {
                            if (ai >= n_alt) return false;
                            row[6] = ach0[ai];
                            row[7] = ach1[ai];
                            row[8] = bb0[ei];
                            row[9] = bb1[ei];
                            row[10] = ab0[ai];
                            row[11] = ab1[ai];
                            ++ai;
                        } else {
                            row[6] = 0;
                            row[7] = 0;
                            row[8] = bb0[ei];
                            row[9] = bb1[ei];
                            row[10] = 0;
                            row[11] = 0;
                        }
                    }
                }
                if (ai != n_alt) return false;
                break;
            }
            case TPF_SPARSE_W2R: {
                const uint8_t* hdr_p = nullptr;
                uint32_t vbytes = 0;
                if (!detail::pf_take_span(src, src_len, pos, sizeof(SparseW2RHeader), hdr_p) ||
                    !detail::pf_read_u32(src, src_len, pos, vbytes)) {
                    return false;
                }
                SparseW2RHeader sh{};
                std::memcpy(&sh, hdr_p, sizeof(SparseW2RHeader));
                const uint64_t bw_b = static_cast<uint64_t>(sh.bitmap_words) * 8u;
                const uint64_t sb_b = static_cast<uint64_t>(sh.super_blocks) * 4u;
                const uint64_t nz_b = static_cast<uint64_t>(sh.num_nonzero) * 2u;
                const uint64_t bits_off = 64ull;
                const uint64_t super_off = (bits_off + bw_b + 63ull) & ~63ull;
                const uint64_t nz_off = (super_off + sb_b + 63ull) & ~63ull;
                const uint64_t total_len = (nz_off + nz_b + 63ull) & ~63ull;
                if (total_len != out_len || static_cast<uint64_t>(sh.bitmap_words) * 64u > 0xFFFFFFFFull) return false;
                const uint32_t max_bits = sh.bitmap_words * 64u;
                const uint8_t* vp = nullptr;
                const uint8_t* r_lo = nullptr;
                const uint8_t* r_hi = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, vbytes, vp) ||
                    !detail::pf_take_span(src, src_len, pos, sh.num_nonzero, r_lo) ||
                    !detail::pf_take_span(src, src_len, pos, sh.num_nonzero, r_hi)) {
                    return false;
                }
                if (out_len > 0) std::memset(out, 0, out_len);
                std::memcpy(out, hdr_p, sizeof(SparseW2RHeader));
                uint8_t* bits_out = out + static_cast<size_t>(bits_off);
                uint8_t* nz_out = out + static_cast<size_t>(nz_off);
                uint32_t vpos = 0;
                uint32_t idx = 0;
                for (uint32_t j = 0; j < sh.num_nonzero; ++j) {
                    uint32_t d = 0;
                    uint32_t shift = 0;
                    while (true) {
                        if (vpos >= vbytes || shift >= 32u) return false;
                        const uint8_t byte = vp[vpos++];
                        d |= static_cast<uint32_t>(byte & 0x7Fu) << shift;
                        if ((byte & 0x80u) == 0u) break;
                        shift += 7u;
                    }
                    if ((j > 0u && d == 0u) || d >= max_bits || idx >= max_bits - d) return false;
                    idx += d;
                    bits_out[idx >> 3] |= static_cast<uint8_t>(1u << (idx & 7u));
                    nz_out[static_cast<size_t>(j) * 2u + 0u] = r_lo[j];
                    nz_out[static_cast<size_t>(j) * 2u + 1u] = r_hi[j];
                }
                if (vpos != vbytes) return false;
                if (!detail::pf_build_popcnt_superblocks(bits_out, sh.bitmap_words, sh.super_blocks,
                                                         out + static_cast<size_t>(super_off), static_cast<size_t>(sb_b))) {
                    return false;
                }
                break;
            }
            case TPF_CANDS_V5_REP_LP: {
                uint32_t count = 0, uniq_count = 0, wm_off = 0, wm_cnt = 0;
                if (!detail::pf_read_u32(src, src_len, pos, count) ||
                    !detail::pf_read_u32(src, src_len, pos, uniq_count) ||
                    !detail::pf_read_u32(src, src_len, pos, wm_off) ||
                    !detail::pf_read_u32(src, src_len, pos, wm_cnt)) {
                    return false;
                }
                if (static_cast<uint64_t>(count) * 5u != out_len || uniq_count > count) return false;
                const uint64_t wm_base_bytes = (((static_cast<uint64_t>(wm_cnt) + 31u) >> 5) * 4u + 7u) & ~7ull;
                const uint64_t wm_ent_off = static_cast<uint64_t>(wm_off) + wm_base_bytes;
                const uint64_t wm_end = wm_ent_off + static_cast<uint64_t>(wm_cnt) * 3u;
                if (wm_end > dst_len || !(wm_end <= out_off || static_cast<uint64_t>(wm_off) >= static_cast<uint64_t>(out_off) + out_len)) {
                    return false;
                }
                const size_t rep_bytes = (static_cast<size_t>(count) + 7u) >> 3;
                const uint8_t* rep_bits = nullptr;
                const uint8_t* u_b0 = nullptr;
                const uint8_t* u_b1 = nullptr;
                const uint8_t* u_co2 = nullptr;
                const uint8_t* ef = nullptr;
                const uint8_t* dlp0 = nullptr;
                const uint8_t* dlp1 = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, rep_bytes, rep_bits) ||
                    !detail::pf_take_span(src, src_len, pos, uniq_count, u_b0) ||
                    !detail::pf_take_span(src, src_len, pos, uniq_count, u_b1) ||
                    !detail::pf_take_span(src, src_len, pos, uniq_count, u_co2) ||
                    !detail::pf_take_span(src, src_len, pos, count, ef) ||
                    !detail::pf_take_span(src, src_len, pos, count, dlp0) ||
                    !detail::pf_take_span(src, src_len, pos, count, dlp1)) {
                    return false;
                }
                const uint8_t* wm_ent = dst + static_cast<size_t>(wm_ent_off);
                uint8_t pb0 = 0, pb1 = 0, pco2 = 0;
                uint32_t ui = 0;
                uint32_t i = 0;
                for (uint32_t w = 0; w < wm_cnt; ++w) {
                    const uint32_t cc = static_cast<uint32_t>((wm_ent[static_cast<size_t>(w) * 3u + 1u] >> 5) + 1u);
                    uint32_t prev_lp = 0;
                    for (uint32_t j = 0; j < cc; ++j) {
                        if (i >= count) return false;
                        const bool is_rep = ((rep_bits[i >> 3] >> (i & 7u)) & 1u) != 0;
                        if (is_rep) {
                            if (i == 0) return false;
                        } else {
                            if (ui >= uniq_count) return false;
                            pb0 = u_b0[ui];
                            pb1 = u_b1[ui];
                            pco2 = u_co2[ui];
                            ++ui;
                        }
                        const uint32_t dlp = static_cast<uint32_t>(dlp0[i]) | (static_cast<uint32_t>(dlp1[i] & 0x0Fu) << 8);
                        const uint32_t lp = (j == 0u) ? dlp : ((prev_lp + dlp) & 0xFFFu);
                        prev_lp = lp;
                        const uint8_t lp_lo = static_cast<uint8_t>(lp & 0xFFu);
                        const uint8_t lp_hi = static_cast<uint8_t>((lp >> 8) & 0x0Fu);
                        uint8_t* row = out + static_cast<size_t>(i) * 5u;
                        row[0] = pb0;
                        row[1] = pb1;
                        row[2] = static_cast<uint8_t>((pco2 & 0x0Fu) | ((ef[i] & 0x0Fu) << 4));
                        row[3] = static_cast<uint8_t>((ef[i] >> 4) | ((lp_lo & 0x0Fu) << 4));
                        row[4] = static_cast<uint8_t>((lp_lo >> 4) | (lp_hi << 4));
                        ++i;
                    }
                }
                if (i != count || ui != uniq_count) return false;
                break;
            }
            case TPF_CANDS_V5_REP_LP_SLICE: {
                uint32_t count = 0, uniq_count = 0, wm_off = 0, wm_cnt = 0, w_begin = 0, w_end = 0;
                if (!detail::pf_read_u32(src, src_len, pos, count) ||
                    !detail::pf_read_u32(src, src_len, pos, uniq_count) ||
                    !detail::pf_read_u32(src, src_len, pos, wm_off) ||
                    !detail::pf_read_u32(src, src_len, pos, wm_cnt) ||
                    !detail::pf_read_u32(src, src_len, pos, w_begin) ||
                    !detail::pf_read_u32(src, src_len, pos, w_end)) {
                    return false;
                }
                if (w_begin > w_end || w_end > wm_cnt ||
                    static_cast<uint64_t>(count) * 5u != out_len || uniq_count > count) {
                    return false;
                }
                const uint64_t wm_base_bytes = (((static_cast<uint64_t>(wm_cnt) + 31u) >> 5) * 4u + 7u) & ~7ull;
                const uint64_t wm_ent_off = static_cast<uint64_t>(wm_off) + wm_base_bytes;
                const uint64_t wm_end = wm_ent_off + static_cast<uint64_t>(wm_cnt) * 3u;
                if (wm_end > dst_len || !(wm_end <= out_off || static_cast<uint64_t>(wm_off) >= static_cast<uint64_t>(out_off) + out_len)) {
                    return false;
                }
                const size_t rep_bytes = (static_cast<size_t>(count) + 7u) >> 3;
                const uint8_t* rep_bits = nullptr;
                const uint8_t* u_b0 = nullptr;
                const uint8_t* u_b1 = nullptr;
                const uint8_t* u_co2 = nullptr;
                const uint8_t* ef = nullptr;
                const uint8_t* dlp0 = nullptr;
                const uint8_t* dlp1 = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, rep_bytes, rep_bits) ||
                    !detail::pf_take_span(src, src_len, pos, uniq_count, u_b0) ||
                    !detail::pf_take_span(src, src_len, pos, uniq_count, u_b1) ||
                    !detail::pf_take_span(src, src_len, pos, uniq_count, u_co2) ||
                    !detail::pf_take_span(src, src_len, pos, count, ef) ||
                    !detail::pf_take_span(src, src_len, pos, count, dlp0) ||
                    !detail::pf_take_span(src, src_len, pos, count, dlp1)) {
                    return false;
                }
                const uint8_t* wm_ent = dst + static_cast<size_t>(wm_ent_off);
                uint8_t pb0 = 0, pb1 = 0, pco2 = 0;
                uint32_t ui = 0;
                uint32_t i = 0;
                for (uint32_t w = w_begin; w < w_end; ++w) {
                    const uint32_t cc = static_cast<uint32_t>((wm_ent[static_cast<size_t>(w) * 3u + 1u] >> 5) + 1u);
                    uint32_t prev_lp = 0;
                    for (uint32_t j = 0; j < cc; ++j) {
                        if (i >= count) return false;
                        const bool is_rep = ((rep_bits[i >> 3] >> (i & 7u)) & 1u) != 0;
                        if (is_rep) {
                            if (i == 0) return false;
                        } else {
                            if (ui >= uniq_count) return false;
                            pb0 = u_b0[ui];
                            pb1 = u_b1[ui];
                            pco2 = u_co2[ui];
                            ++ui;
                        }
                        const uint32_t dlp = static_cast<uint32_t>(dlp0[i]) | (static_cast<uint32_t>(dlp1[i] & 0x0Fu) << 8);
                        const uint32_t lp = (j == 0u) ? dlp : ((prev_lp + dlp) & 0xFFFu);
                        prev_lp = lp;
                        const uint8_t lp_lo = static_cast<uint8_t>(lp & 0xFFu);
                        const uint8_t lp_hi = static_cast<uint8_t>((lp >> 8) & 0x0Fu);
                        uint8_t* row = out + static_cast<size_t>(i) * 5u;
                        row[0] = pb0;
                        row[1] = pb1;
                        row[2] = static_cast<uint8_t>((pco2 & 0x0Fu) | ((ef[i] & 0x0Fu) << 4));
                        row[3] = static_cast<uint8_t>((ef[i] >> 4) | ((lp_lo & 0x0Fu) << 4));
                        row[4] = static_cast<uint8_t>((lp_lo >> 4) | (lp_hi << 4));
                        ++i;
                    }
                }
                if (i != count || ui != uniq_count) return false;
                break;
            }
            case TPF_CORE_BG_8B: {
                uint32_t nb = 0, ne = 0, n_alt = 0;
                if (!detail::pf_read_u32(src, src_len, pos, nb) ||
                    !detail::pf_read_u32(src, src_len, pos, ne) ||
                    !detail::pf_read_u32(src, src_len, pos, n_alt)) {
                    return false;
                }
                if (nb == 0 || (nb & 63u) != 0u || n_alt > ne) return false;
                const uint64_t hdr_b = sizeof(CompactCoreBg8Header);
                const uint64_t s_bytes = (static_cast<uint64_t>(nb >> 6) + 1u) * 4u;
                const uint64_t l_bytes = (static_cast<uint64_t>(nb) + 1u + 3u) & ~3ull;
                const uint64_t abw = (static_cast<uint64_t>(ne) + 63ull) >> 6;
                const uint64_t asb = (static_cast<uint64_t>(ne) + 255ull) >> 8;
                const uint64_t ab_bytes = abw * 8ull;
                const uint64_t as_bytes = (asb * 4ull + 7ull) & ~7ull;
                const uint64_t off_ab = (hdr_b + s_bytes + l_bytes + 7ull) & ~7ull;
                const uint64_t off_as = off_ab + ab_bytes;
                const uint64_t off_m = off_as + as_bytes;
                const uint64_t off_a = off_m + static_cast<uint64_t>(ne) * sizeof(CompactCoreBgMain8);
                const uint64_t expected_len = off_a + static_cast<uint64_t>(n_alt) * sizeof(CompactCoreBgAlt4);
                if (expected_len != out_len) return false;
                const uint8_t* b_cnts = nullptr;
                const uint8_t* dk[4]{};
                const uint8_t* bch0 = nullptr;
                const uint8_t* bch1 = nullptr;
                const uint8_t* bb0 = nullptr;
                const uint8_t* bb1 = nullptr;
                const uint8_t* has_alt_bits = nullptr;
                const uint8_t* ach0 = nullptr;
                const uint8_t* ach1 = nullptr;
                const uint8_t* ab0 = nullptr;
                const uint8_t* ab1 = nullptr;
                if (!detail::pf_take_span(src, src_len, pos, nb, b_cnts) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[0]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[1]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[2]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, dk[3]) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bch0) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bch1) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bb0) ||
                    !detail::pf_take_span(src, src_len, pos, ne, bb1) ||
                    !detail::pf_take_span(src, src_len, pos, static_cast<size_t>(ab_bytes), has_alt_bits) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ach0) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ach1) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ab0) ||
                    !detail::pf_take_span(src, src_len, pos, n_alt, ab1)) {
                    return false;
                }
                CompactCoreBg8Header h{};
                h.num_buckets = nb;
                h.num_entries = ne;
                h.num_alt = n_alt;
                h.reserved = 0;
                std::memcpy(out, &h, sizeof(h));
                bucket_off.resize(static_cast<size_t>(nb) + 1u);
                uint32_t acc = 0;
                for (uint32_t bi = 0; bi < nb; ++bi) {
                    bucket_off[bi] = acc;
                    acc += b_cnts[bi];
                }
                bucket_off[nb] = acc;
                if (acc != ne) return false;
                uint8_t* super_out = out + hdr_b;
                uint8_t* loc_out = super_out + static_cast<size_t>(s_bytes);
                std::memset(loc_out, 0, static_cast<size_t>(off_ab - (hdr_b + s_bytes)));
                uint32_t cur_sup = 0;
                for (uint32_t bi = 0; bi <= nb; ++bi) {
                    if ((bi & 63u) == 0u) {
                        cur_sup = bucket_off[bi];
                        std::memcpy(super_out + static_cast<size_t>(bi >> 6) * 4u, &cur_sup, 4);
                    }
                    const uint32_t dloc = bucket_off[bi] - cur_sup;
                    if (dloc > 255u) return false;
                    loc_out[bi] = static_cast<uint8_t>(dloc);
                }
                if (ab_bytes > 0) std::memcpy(out + static_cast<size_t>(off_ab), has_alt_bits, static_cast<size_t>(ab_bytes));
                if (!detail::pf_build_popcnt_superblocks(has_alt_bits, static_cast<uint32_t>(abw),
                                                         static_cast<uint32_t>(asb), out + static_cast<size_t>(off_as),
                                                         static_cast<size_t>(as_bytes))) {
                    return false;
                }
                uint8_t* m_out = out + static_cast<size_t>(off_m);
                uint8_t* a_out = out + static_cast<size_t>(off_a);
                uint32_t ai = 0;
                for (uint32_t bi = 0; bi < nb; ++bi) {
                    uint32_t prev_k = 0;
                    const uint32_t s = bucket_off[bi];
                    const uint32_t e = bucket_off[bi + 1];
                    for (uint32_t ei = s; ei < e; ++ei) {
                        const uint32_t dk_v = static_cast<uint32_t>(dk[0][ei]) |
                                              (static_cast<uint32_t>(dk[1][ei]) << 8) |
                                              (static_cast<uint32_t>(dk[2][ei]) << 16) |
                                              (static_cast<uint32_t>(dk[3][ei]) << 24);
                        prev_k += dk_v;
                        uint8_t* mrow = m_out + static_cast<size_t>(ei) * 8u;
                        std::memcpy(mrow, &prev_k, 4);
                        mrow[4] = bch0[ei];
                        mrow[5] = bch1[ei];
                        mrow[6] = bb0[ei];
                        if (((has_alt_bits[ei >> 3] >> (ei & 7u)) & 1u) != 0) {
                            if (ai >= n_alt) return false;
                            mrow[7] = static_cast<uint8_t>(bb1[ei] | 0x80u);
                            uint8_t* arow = a_out + static_cast<size_t>(ai) * 4u;
                            arow[0] = ach0[ai];
                            arow[1] = ach1[ai];
                            arow[2] = ab0[ai];
                            arow[3] = ab1[ai];
                            ++ai;
                        } else {
                            mrow[7] = bb1[ei];
                        }
                    }
                }
                if (ai != n_alt) return false;
                break;
            }
            default:
                return false;
        }
    }

    return pos == src_len;
}

inline bool unfilter_tash_chunk(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len) {
    return unfilter_tash_image(src, src_len, dst, dst_len);
}

} // namespace tashkeel
