/*
This file is a part of the NV Speech Player project. 
URL: https://bitbucket.org/nvaccess/speechplayer
Copyright 2014 NV Access Limited.
This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License, as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.
This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
This license can be found at:
http://www.gnu.org/licenses/gpl.html
*/

/*
Cut down to what eSpeak uses (Klatt 6): voicing, aspiration and the cascade formants.
Vibrato, turbulence, frication and the parallel formants were always zero here.
*/

#ifndef SPEECHPLAYER_H
#define SPEECHPLAYER_H

#ifdef __cplusplus
extern "C" {
#endif

typedef double speechPlayer_frameParam_t;

// Only speechPlayer_frameParam_t members: a fade walks them as an array.
typedef struct {
	speechPlayer_frameParam_t voicePitch; // fundamental frequency of voice (phonation) in hz
	speechPlayer_frameParam_t voiceAmplitude; // amplitude of voice (phonation) source between 0 and 1
	speechPlayer_frameParam_t aspirationAmplitude; // amplitude of aspiration (voiceless h, whisper) source between 0 and 1
	speechPlayer_frameParam_t cf1, cf2, cf3, cf4, cf5, cf6, cfN0, cfNP; // frequencies of standard cascade formants, nasal (anti) 0 and nasal pole in hz
	speechPlayer_frameParam_t cb1, cb2, cb3, cb4, cb5, cb6, cbN0, cbNP; // bandwidths of standard cascade formants, nasal (anti) 0 and nasal pole in hz
	speechPlayer_frameParam_t caNP; // amplitude from 0 to 1 of cascade nasal pole formant
	speechPlayer_frameParam_t preFormantGain; // amplitude from 0 to 1 of all vocal tract sound before entering formant resonators. Useful for stopping/starting speech
	speechPlayer_frameParam_t outputGain; // amplitude from 0 to 1 of final output (master volume)
	speechPlayer_frameParam_t endVoicePitch; // pitch of voice at the end of the frame length
} speechPlayer_frame_t;

typedef struct {
	short value;
} sample;

typedef struct speechPlayer speechPlayer_t;

speechPlayer_t *speechPlayer_initialize(int sampleRate);
// Fades from the frame before to this one over fadeDuration samples, at least 1.
void speechPlayer_queueFrame(speechPlayer_t *player, const speechPlayer_frame_t *frame, unsigned int minFrameDuration, unsigned int fadeDuration);
// Returns how many samples were written: fewer than asked when the queued frames run out.
int speechPlayer_synthesize(speechPlayer_t *player, unsigned int sampleCount, sample *sampleBuf);
void speechPlayer_terminate(speechPlayer_t *player);

#ifdef __cplusplus
}
#endif

#endif
