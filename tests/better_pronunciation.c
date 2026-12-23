/*
 * Copyright (C) 2026
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write see:
 *             <http://www.gnu.org/licenses/>.
 */

// Fork: espeakOPTIONS bit 1 (better pronunciation) loads "<name>-better"
// dictionaries. Turning it on or off must take effect for the voice already
// loaded, and off must read exactly as before; a language without a better
// dictionary keeps its own.

#include "config.h"
#include "test_assert.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <espeak-ng/espeak_ng.h>

static void phonemes(const char *text, char *out, size_t size)
{
	const void *p = text;
	const char *ph = espeak_TextToPhonemes(&p, espeakCHARS_AUTO, 0);
	snprintf(out, size, "%s", ph ? ph : "");
}

static void check(const char *voice, const char *text, int expect_change)
{
	char off[200], on[200], off_again[200];

	printf("testing %s \"%s\"\n", voice, text);
	TEST_ASSERT(espeak_SetVoiceByName(voice) == EE_OK);
	TEST_ASSERT(espeak_SetParameter(espeakOPTIONS, 0, 0) == EE_OK);
	phonemes(text, off, sizeof(off));
	TEST_ASSERT(espeak_SetParameter(espeakOPTIONS, 2, 0) == EE_OK);
	phonemes(text, on, sizeof(on));
	TEST_ASSERT(espeak_SetParameter(espeakOPTIONS, 0, 0) == EE_OK);
	phonemes(text, off_again, sizeof(off_again));

	printf("  off \"%s\" on \"%s\"\n", off, on);
	TEST_ASSERT(strcmp(off, off_again) == 0);
	if (expect_change) {
		TEST_ASSERT(strcmp(off, on) != 0);
	} else {
		TEST_ASSERT(strcmp(off, on) == 0);
	}
}

int main(int argc, char **argv)
{
	(void)argc;
	(void)argv;

	TEST_ASSERT(espeak_Initialize(AUDIO_OUTPUT_SYNCHRONOUS, 0, NULL, espeakINITIALIZE_DONT_EXIT) == 22050);
	check("nl", "sherry", 1);                   // nl-better: English loanwords the Dutch way
	check("sv", "Vi ses kl.", 1);               // sv-better: common abbreviations in full
	check("en", "hello", 0);                    // no en-better
	check("ru", "елка и самолет", 1);           // ru-yo: read as with ё
	check("ru", "Ребенок", 1);
	check("ru", "ёлка и самолёт", 0);           // already right
	check("ru", "все небо осел", 0);           // right with е too, so left alone
	check("ru", "е", 0);
	check("uk", "елка", 0);                     // Russian only
	{
		char typed[200], right[200];
		TEST_ASSERT(espeak_SetVoiceByName("ru") == EE_OK);
		TEST_ASSERT(espeak_SetParameter(espeakOPTIONS, 2, 0) == EE_OK);
		phonemes("самолет зеленые елки щетка желтый мед", typed, sizeof(typed));
		phonemes("самолёт зелёные ёлки щётка жёлтый мёд", right, sizeof(right));
		TEST_ASSERT(strcmp(typed, right) == 0);
		TEST_ASSERT(espeak_SetParameter(espeakOPTIONS, 0, 0) == EE_OK);
	}
	// a voice loaded while the option is on gets its better dictionary at once
	TEST_ASSERT(espeak_SetParameter(espeakOPTIONS, 2, 0) == EE_OK);
	TEST_ASSERT(espeak_SetVoiceByName("nl") == EE_OK);
	{
		char on[200], off[200];
		phonemes("sherry", on, sizeof(on));
		TEST_ASSERT(espeak_SetParameter(espeakOPTIONS, 0, 0) == EE_OK);
		phonemes("sherry", off, sizeof(off));
		TEST_ASSERT(strcmp(on, off) != 0);
	}
	TEST_ASSERT(espeak_Terminate() == EE_OK);
	return 0;
}
