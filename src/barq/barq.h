/* A C interface to Barq (see README.md). None of these throw. */
#ifndef BARQ_H
#define BARQ_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

#if defined(_WIN32) && defined(BARQ_DLL)
#define BARQ_EXPORT __declspec(dllexport)
#else
#define BARQ_EXPORT
#endif

/* UTF-8 path of barq.tash; NULL when it cannot be read or is damaged. */
BARQ_EXPORT void *barq_open(const char *path);

/* UTF-8 text with vowel marks added, the writer's own marks kept. malloc'd
 * and 0-terminated; free it with barq_free. NULL on failure. Any thread. */
BARQ_EXPORT char *barq_mark(const void *barq, const char *text, size_t length, size_t *out_length);

BARQ_EXPORT void barq_free(char *text);
BARQ_EXPORT void barq_close(void *barq);

#ifdef __cplusplus
}
#endif

#endif
