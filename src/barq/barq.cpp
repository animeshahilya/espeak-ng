#include "barq.h"

#include <cstdlib>
#include <cstring>
#include <memory>
#include <string>

#include "tashkeel/diacritizer.hpp"

using tashkeel::Diacritizer;

extern "C" {

void *barq_open(const char *path) {
  try {
    auto barq = std::make_unique<Diacritizer>();
    if (path == nullptr || !barq->load(path)) return nullptr;
    return barq.release();
  } catch (...) {
    return nullptr;
  }
}

char *barq_mark(const void *barq, const char *text, size_t length, size_t *out_length) {
  try {
    if (barq == nullptr || text == nullptr) return nullptr;
    const auto *engine = static_cast<const Diacritizer *>(barq);
    Diacritizer::RunOptions options = engine->default_run_options();
    options.restore_spelling = false;
    options.preserve_input_diac = true;
    const std::string marked = engine->diacritize(text, length, options);
    char *out = static_cast<char *>(std::malloc(marked.size() + 1));
    if (out == nullptr) return nullptr;
    std::memcpy(out, marked.c_str(), marked.size() + 1);
    if (out_length != nullptr) *out_length = marked.size();
    return out;
  } catch (...) {
    return nullptr;
  }
}

void barq_free(char *text) {
  std::free(text);
}

void barq_close(void *barq) {
  delete static_cast<Diacritizer *>(barq);
}

}
