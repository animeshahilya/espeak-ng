/*
 * Copyright (C) 2026 Animesh Ahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

/*
 * Leaves a note when native code crashes, for util/ProblemReporter. Android 12
 * and newer tell an app how it crashed; before that only a signal handler can.
 *
 * The note is one line: the signal, then places in this library as hex offsets
 * ("0" = outside it): where it crashed, who called, and the callers whose
 * return addresses are still on the stack. Only values that point into this
 * library's code are written, so nothing spoken can be in it.
 *
 * Everything the handler does is async-signal-safe, and the crash always goes
 * on to the handler that was there before (Android's own).
 */

#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <ucontext.h>
#include <unistd.h>

#define STACK_WORDS 512
#define MAX_PLACES 24

static const struct { int number; const char *name; } SIGNALS[] = {
  { SIGSEGV, "SIGSEGV" }, { SIGBUS, "SIGBUS" }, { SIGABRT, "SIGABRT" },
  { SIGILL, "SIGILL" }, { SIGFPE, "SIGFPE" }, { SIGTRAP, "SIGTRAP" },
};
#define SIGNAL_COUNT (sizeof(SIGNALS) / sizeof(SIGNALS[0]))

static struct sigaction s_before[SIGNAL_COUNT];
static int s_file = -1;
static uintptr_t s_base, s_codeStart, s_codeEnd;
static atomic_flag s_noted = ATOMIC_FLAG_INIT;

/* " 1a2b", or " 0" for an address outside this library. */
static size_t put_place(char *out, uintptr_t address)
{
  uintptr_t offset = address >= s_codeStart && address < s_codeEnd ? address - s_base : 0;
  char digits[2 * sizeof(offset)];
  size_t n = 0;
  do {
    digits[n++] = "0123456789abcdef"[offset & 15];
    offset >>= 4;
  } while (offset != 0);
  size_t length = 0;
  out[length++] = ' ';
  while (n > 0) out[length++] = digits[--n];
  return length;
}

static void note(const char *name, const mcontext_t *m)
{
#if defined(__arm__)
  const uintptr_t at = m->arm_pc, caller = m->arm_lr, sp = m->arm_sp;
#elif defined(__aarch64__)
  const uintptr_t at = m->pc, caller = m->regs[30], sp = m->sp;
#elif defined(__i386__)
  const uintptr_t at = m->gregs[REG_EIP], caller = 0, sp = m->gregs[REG_ESP];
#elif defined(__x86_64__)
  const uintptr_t at = m->gregs[REG_RIP], caller = 0, sp = m->gregs[REG_RSP];
#else
#error "Where does this processor keep its program counter?"
#endif
  char line[16 + (MAX_PLACES + 2) * (1 + 2 * sizeof(uintptr_t))];
  size_t length = 0;
  while (name[length] != '\0') {
    line[length] = name[length];
    length++;
  }
  length += put_place(line + length, at);
  length += put_place(line + length, caller);
  /* Written before the stack is looked at: a broken stack pointer ends the process there. */
  if (write(s_file, line, length) < 0) return;

  length = 0;
  int places = 0;
  const uintptr_t *stack = (const uintptr_t *)(sp & ~(sizeof(uintptr_t) - 1));
  for (int i = 0; i < STACK_WORDS && places < MAX_PLACES; i++) {
    if (stack[i] >= s_codeStart && stack[i] < s_codeEnd) {
      length += put_place(line + length, stack[i]);
      places++;
    }
  }
  if (write(s_file, line, length) < 0) return;
}

static void on_crash(int number, siginfo_t *info, void *context)
{
  size_t i = 0;
  while (i < SIGNAL_COUNT - 1 && SIGNALS[i].number != number) i++;
  if (!atomic_flag_test_and_set(&s_noted))
    note(SIGNALS[i].name, &((const ucontext_t *)context)->uc_mcontext);

  const struct sigaction *before = &s_before[i];
  if (before->sa_flags & SA_SIGINFO) {
    before->sa_sigaction(number, info, context);
  } else if (before->sa_handler != SIG_DFL && before->sa_handler != SIG_IGN) {
    before->sa_handler(number);
  } else {
    signal(number, SIG_DFL);
    raise(number);
  }
}

static int find_code(struct dl_phdr_info *info, size_t size, void *unused)
{
  const uintptr_t here = (uintptr_t)&on_crash;
  for (int i = 0; i < info->dlpi_phnum; i++) {
    const ElfW(Phdr) *part = &info->dlpi_phdr[i];
    const uintptr_t start = info->dlpi_addr + part->p_vaddr;
    if (part->p_type == PT_LOAD && here >= start && here < start + part->p_memsz) {
      s_base = info->dlpi_addr;
      s_codeStart = start;
      s_codeEnd = start + part->p_memsz;
      return 1;
    }
  }
  return 0;
}

/** Empties the file and writes the next native crash to it. Once per process. */
JNIEXPORT jboolean
JNICALL Java_com_animeshahilya_espeakng_SpeechSynthesis_nativeNoteCrashes(
    JNIEnv *env, jclass clazz, jstring path)
{
  if (s_file >= 0 || !dl_iterate_phdr(find_code, NULL)) return JNI_FALSE;
  const char *name = (*env)->GetStringUTFChars(env, path, NULL);
  if (name == NULL) return JNI_FALSE;
  s_file = open(name, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  (*env)->ReleaseStringUTFChars(env, path, name);
  if (s_file < 0) return JNI_FALSE;

  struct sigaction action;
  memset(&action, 0, sizeof(action));
  sigfillset(&action.sa_mask);
  action.sa_sigaction = on_crash;
  action.sa_flags = SA_SIGINFO | SA_ONSTACK;
  for (size_t i = 0; i < SIGNAL_COUNT; i++) {
    sigaction(SIGNALS[i].number, NULL, &s_before[i]); /* known before the first crash can come */
    sigaction(SIGNALS[i].number, &action, NULL);
  }
  return JNI_TRUE;
}
