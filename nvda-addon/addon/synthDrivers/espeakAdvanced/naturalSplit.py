# eSpeak NG Advanced for NVDA: ONNX protobuf graph alignment and VITS split helpers.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""Pure-Python ONNX ModelProto editor for VITS split streaming & duration outputs.

Mirrors Android's PiperAlignment and PiperSplit without requiring the external
`onnx` Python package: streams/slices memory-mapped protobuf bytes so a 60+ MB
model never needs an AST copy in memory.
"""

import mmap
import os
import shutil

_WIRE_VARINT = 0
_WIRE_64BIT = 1
_WIRE_LEN = 2
_WIRE_32BIT = 5

_MODEL_GRAPH = 7
_GRAPH_NODE = 1
_GRAPH_INITIALIZER = 5
_GRAPH_INPUT = 11
_GRAPH_OUTPUT = 12
_GRAPH_VALUE_INFO = 13

_NODE_INPUT = 1
_NODE_OUTPUT = 2
_NODE_NAME = 3
_NODE_OP_TYPE = 4
_TENSOR_NAME = 8

_VALUE_INFO_NAME = 1
_VALUE_INFO_TYPE = 2
_TYPE_TENSOR = 1
_TENSOR_TYPE_ELEM = 1
_ELEM_FLOAT = 1

_DECODER_PREFIXES = ("/dec/", "/waveform_decoder/", "/decoder/")
_AUDIO_OUTPUT = "output"


def _varint(v):
	out = bytearray()
	while v & ~0x7F:
		out.append((v & 0x7F) | 0x80)
		v >>= 7
	out.append(v)
	return bytes(out)


def _tag_and_len(field, length):
	return _varint((field << 3) | _WIRE_LEN) + _varint(length)


def _read_varint(buf, pos, limit):
	result = 0
	shift = 0
	while shift < 64 and pos < limit:
		b = buf[pos]
		pos += 1
		result |= (b & 0x7F) << shift
		if not (b & 0x80):
			return result, pos
		shift += 7
	raise ValueError("Malformed protobuf varint")


def _read_string(buf, pos, limit):
	length, pos = _read_varint(buf, pos, limit)
	if length < 0 or pos + length > limit:
		raise ValueError(f"Malformed protobuf string length: {length}")
	return bytes(buf[pos: pos + length]).decode("utf-8", "replace"), pos + length


def _skip(buf, pos, wire, limit):
	if wire == _WIRE_VARINT:
		_, pos = _read_varint(buf, pos, limit)
		return pos
	if wire == _WIRE_64BIT:
		return pos + 8
	if wire == _WIRE_LEN:
		length, pos = _read_varint(buf, pos, limit)
		if length < 0 or pos + length > limit:
			raise ValueError(f"Malformed protobuf wire length: {length}")
		return pos + length
	if wire == _WIRE_32BIT:
		return pos + 4
	raise ValueError(f"Unsupported wire type: {wire}")


def _find_graph(buf, limit):
	pos = 0
	while pos < limit:
		tag_start = pos
		tag, pos = _read_varint(buf, pos, limit)
		field = tag >> 3
		wire = tag & 7
		if field == _MODEL_GRAPH and wire == _WIRE_LEN:
			length, data_start = _read_varint(buf, pos, limit)
			return tag_start, data_start, length
		pos = _skip(buf, pos, wire, limit)
	return None


def _output_entry(name):
	utf8 = name.encode("utf-8")
	name_field = _tag_and_len(_VALUE_INFO_NAME, len(utf8)) + utf8
	return _tag_and_len(_GRAPH_OUTPUT, len(name_field)) + name_field


def _float_input(name):
	utf8 = name.encode("utf-8")
	elem = bytes([(_TENSOR_TYPE_ELEM << 3), _ELEM_FLOAT])
	tensor_type = _tag_and_len(_TYPE_TENSOR, len(elem)) + elem
	info = (
		_tag_and_len(_VALUE_INFO_NAME, len(utf8)) + utf8
		+ _tag_and_len(_VALUE_INFO_TYPE, len(tensor_type)) + tensor_type
	)
	return _tag_and_len(_GRAPH_INPUT, len(info)) + info


def _first_string(buf, start, end, wanted):
	pos = start
	while pos < end:
		tag, pos = _read_varint(buf, pos, end)
		field = tag >> 3
		wire = tag & 7
		if field == wanted and wire == _WIRE_LEN:
			s, _ = _read_string(buf, pos, end)
			return s
		pos = _skip(buf, pos, wire, end)
	return None


def add_duration_output(src_path, out_path):
	"""Write src_path to out_path with the single Ceil duration tensor exposed.

	Returns True if written, False when absent, ambiguous, or already exposed.
	"""
	tmp_path = out_path + ".tmp"
	try:
		with open(src_path, "rb") as f:
			size = os.path.getsize(src_path)
			if size == 0:
				return False
			with mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as buf:
				graph = _find_graph(buf, size)
				if graph is None:
					return False
				tag_start, g_start, g_len = graph
				g_end = g_start + g_len
				ceil_outs = []
				outputs = set()
				pos = g_start
				while pos < g_end:
					tag, pos = _read_varint(buf, pos, g_end)
					field = tag >> 3
					wire = tag & 7
					if wire == _WIRE_LEN and field in (_GRAPH_NODE, _GRAPH_OUTPUT):
						length, msg_start = _read_varint(buf, pos, g_end)
						msg_end = msg_start + length
						if field == _GRAPH_NODE:
							p = msg_start
							node_outs = []
							is_ceil = False
							while p < msg_end:
								t2, p = _read_varint(buf, p, msg_end)
								f2, w2 = t2 >> 3, t2 & 7
								if w2 == _WIRE_LEN and f2 in (_NODE_OUTPUT, _NODE_OP_TYPE):
									s, p = _read_string(buf, p, msg_end)
									if f2 == _NODE_OUTPUT:
										node_outs.append(s)
									else:
										is_ceil = s == "Ceil"
								else:
									p = _skip(buf, p, w2, msg_end)
							if is_ceil:
								ceil_outs.extend(node_outs)
						else:
							name = _first_string(buf, msg_start, msg_end, _VALUE_INFO_NAME)
							if name is not None:
								outputs.add(name)
						pos = msg_end
					else:
						pos = _skip(buf, pos, wire, g_end)
				if len(ceil_outs) != 1 or ceil_outs[0] in outputs:
					return False
				entry = _output_entry(ceil_outs[0])
				with open(tmp_path, "wb") as dst:
					dst.write(buf[:tag_start])
					dst.write(_tag_and_len(_MODEL_GRAPH, g_len + len(entry)))
					dst.write(buf[g_start:g_end])
					dst.write(entry)
					dst.write(buf[g_end:size])
		os.replace(tmp_path, out_path)
		return True
	except Exception:
		try:
			os.remove(tmp_path)
		except OSError:
			pass
		return False


class _Entry:
	__slots__ = ("field", "start", "end", "inputs", "outputs", "name", "op_type")

	def __init__(self, field, start, end):
		self.field = field
		self.start = start
		self.end = end
		self.inputs = []
		self.outputs = []
		self.name = ""
		self.op_type = ""


def _parse_entries(buf, g_start, g_len):
	entries = []
	pos = g_start
	g_end = g_start + g_len
	while pos < g_end:
		start = pos
		tag, pos = _read_varint(buf, pos, g_end)
		field = tag >> 3
		wire = tag & 7
		if wire == _WIRE_LEN and field in (_GRAPH_NODE, _GRAPH_INITIALIZER, _GRAPH_OUTPUT):
			length, msg_start = _read_varint(buf, pos, g_end)
			e = _Entry(field, start, msg_start + length)
			if field == _GRAPH_NODE:
				p = msg_start
				while p < e.end:
					t2, p = _read_varint(buf, p, e.end)
					f2, w2 = t2 >> 3, t2 & 7
					if w2 == _WIRE_LEN and _NODE_INPUT <= f2 <= _NODE_OP_TYPE:
						s, p = _read_string(buf, p, e.end)
						if f2 == _NODE_INPUT:
							e.inputs.append(s)
						elif f2 == _NODE_OUTPUT:
							e.outputs.append(s)
						elif f2 == _NODE_NAME:
							e.name = s
						else:
							e.op_type = s
					else:
						p = _skip(buf, p, w2, e.end)
			else:
				e.name = _first_string(
					buf, msg_start, e.end, _VALUE_INFO_NAME if field == _GRAPH_OUTPUT else _TENSOR_NAME
				) or ""
			pos = e.end
			entries.append(e)
		else:
			pos = _skip(buf, pos, wire, g_end)
			entries.append(_Entry(field, start, pos))
	return entries


def _is_decoder(node_name):
	return any(node_name.startswith(p) for p in _DECODER_PREFIXES)


def _before_qdq(tensor, producers, weights):
	dq = producers.get(tensor)
	if dq is None or dq.op_type != "DequantizeLinear" or not dq.inputs:
		return tensor
	q = producers.get(dq.inputs[0])
	if q is None or q.op_type != "QuantizeLinear" or not q.inputs:
		return tensor
	if any(n and n not in weights for n in q.inputs[1:]) or any(n and n not in weights for n in dq.inputs[1:]):
		return tensor
	return q.inputs[0]


def _boundary(entries, producers):
	weights = {e.name for e in entries if e.field == _GRAPH_INITIALIZER}
	latent = None
	first_conv = None
	crossing = []
	seen_cross = set()
	for e in entries:
		if e.field != _GRAPH_NODE or not _is_decoder(e.name):
			continue
		if e.op_type == "Conv" and e.inputs:
			if latent is None and "/conv_pre/" in e.name:
				latent = e.inputs[0]
			if first_conv is None:
				first_conv = e.inputs[0]
		for inp in e.inputs:
			p = producers.get(inp)
			if p is not None and not _is_decoder(p.name) and not all(n in weights for n in p.inputs):
				if inp not in seen_cross:
					seen_cross.add(inp)
					crossing.append(inp)
	if latent is None:
		latent = first_conv
	if latent is None or latent not in seen_cross:
		return None
	rest = sorted(_before_qdq(c, producers, weights) for c in crossing if c != latent)
	return [_before_qdq(latent, producers, weights)] + rest


def _needed(targets, producers, stop):
	nodes = set()
	seen = set()
	todo = list(targets)
	while todo:
		t = todo.pop()
		if t in stop or t in seen:
			continue
		seen.add(t)
		p = producers.get(t)
		if p is not None and p not in nodes:
			nodes.add(p)
			for inp in p.inputs:
				if inp:
					todo.append(inp)
	return nodes


def _write_subgraph(buf, size, graph, entries, nodes, keep_inputs, extra, out_path):
	tag_start, g_start, g_len = graph
	g_end = g_start + g_len
	read_tensors = {inp for n in nodes for inp in n.inputs}
	kept = []
	length = sum(len(b) for b in extra)
	for e in entries:
		if e.field == _GRAPH_NODE:
			keep = e in nodes
		elif e.field == _GRAPH_INITIALIZER:
			keep = e.name in read_tensors
		elif e.field == _GRAPH_INPUT:
			keep = keep_inputs
		elif e.field in (_GRAPH_OUTPUT, _GRAPH_VALUE_INFO):
			keep = False
		else:
			keep = True
		if keep:
			kept.append(e)
			length += e.end - e.start
	tmp_path = out_path + ".tmp"
	with open(tmp_path, "wb") as dst:
		dst.write(buf[:tag_start])
		dst.write(_tag_and_len(_MODEL_GRAPH, length))
		for e in kept:
			dst.write(buf[e.start:e.end])
		for b in extra:
			dst.write(b)
		dst.write(buf[g_end:size])
	os.replace(tmp_path, out_path)


def split_vits(src_path, enc_path, dec_path):
	"""Split a VITS model into encoder and decoder ONNX files (PiperSplit parity).

	Returns True when split cleanly, False when not splittable.
	"""
	try:
		with open(src_path, "rb") as f:
			size = os.path.getsize(src_path)
			if size == 0:
				return False
			with mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as buf:
				graph = _find_graph(buf, size)
				if graph is None:
					return False
				entries = _parse_entries(buf, graph[1], graph[2])
				producers = {out: e for e in entries if e.field == _GRAPH_NODE for out in e.outputs}
				audio = None
				for e in entries:
					if e.field == _GRAPH_OUTPUT:
						if e.name == _AUDIO_OUTPUT:
							audio = _AUDIO_OUTPUT
							break
						if audio is None:
							audio = e.name
				boundary = _boundary(entries, producers)
				if boundary is None or audio is None or audio not in producers:
					return False
				durations = None
				for e in entries:
					if e.field == _GRAPH_NODE and e.op_type == "Ceil" and len(e.outputs) == 1:
						durations = e.outputs[0] if durations is None else ""
				enc_outputs = list(boundary)
				if durations:
					enc_outputs.append(durations)
				enc_nodes = _needed(enc_outputs, producers, set())
				dec_nodes = _needed([audio], producers, set(boundary))
				enc_extra = [_output_entry(name) for name in enc_outputs]
				dec_extra = [_float_input(name) for name in boundary] + [_output_entry(audio)]
				_write_subgraph(buf, size, graph, entries, enc_nodes, True, enc_extra, enc_path)
				_write_subgraph(buf, size, graph, entries, dec_nodes, False, dec_extra, dec_path)
				return True
	except Exception:
		for p in (enc_path, dec_path, enc_path + ".tmp", dec_path + ".tmp"):
			try:
				os.remove(p)
			except OSError:
				pass
		return False
