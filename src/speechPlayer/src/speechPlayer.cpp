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
Based on klsyn-88, found at http://linguistics.berkeley.edu/phonlab/resources/

Everything below runs once per sample, so work is skipped wherever the result is known.
The sums themselves are the original ones: Klatt 6 voices must sound exactly as in NVDA.
*/

#include <cmath>
#include <cstdlib>
#include <queue>
#include "speechPlayer.h"

namespace {

const double PI = 3.14159265358979323846;
const double PITWO = PI*2;
const int NUM_PARAMS = sizeof(speechPlayer_frame_t)/sizeof(speechPlayer_frameParam_t);

double fade(double oldVal, double newVal, double ratio) {
	return oldVal+((newVal-oldVal)*ratio);
}

int clamp(int value, int limit) {
	return value > limit ? limit : value < -limit ? -limit : value;
}

struct FrameRequest {
	speechPlayer_frame_t frame;
	unsigned int minNumSamples;
	unsigned int numFadeSamples;
	double voicePitchInc;
};

// The frame for each sample: the queued ones in turn, faded from one to the next.
class FrameQueue {
	std::queue<FrameRequest> waiting;
	FrameRequest from; // being held, or faded from
	FrameRequest to; // being faded to
	speechPlayer_frame_t current;
	int changing[NUM_PARAMS]; // the params in which from and to differ
	int numChanging;
	unsigned int sampleCounter;
	bool started, fading, empty;

	void startFade() {
		to = waiting.front();
		waiting.pop();
		if (!started) { // the first frame fades in from silence
			from.frame = to.frame;
			from.frame.preFormantGain = 0;
			started = true;
		}
		to.frame.voicePitch += to.voicePitchInc*to.numFadeSamples;
		numChanging = 0;
		for (int i = 0; i < NUM_PARAMS; ++i) {
			if (param(from.frame, i) != param(to.frame, i))
				changing[numChanging++] = i;
		}
		sampleCounter = 0;
		fading = true;
		empty = false;
	}

	static double &param(speechPlayer_frame_t &frame, int i) {
		return ((speechPlayer_frameParam_t *)&frame)[i];
	}

public:
	FrameQueue(): from(), to(), current(), numChanging(0), sampleCounter(0), started(false), fading(false), empty(true) {}

	void add(const speechPlayer_frame_t &frame, unsigned int minNumSamples, unsigned int numFadeSamples) {
		waiting.push({ frame, minNumSamples, numFadeSamples, (frame.endVoicePitch-frame.voicePitch)/minNumSamples });
	}

	// NULL once the queued frames have run out.
	const speechPlayer_frame_t *next() {
		sampleCounter++;
		if (fading) {
			if (sampleCounter > to.numFadeSamples) {
				from = to;
				fading = false;
			} else {
				if (sampleCounter == 1)
					current = from.frame;
				double ratio = (double)sampleCounter/to.numFadeSamples;
				for (int n = 0; n < numChanging; ++n) {
					int i = changing[n];
					param(current, i) = fade(param(from.frame, i), param(to.frame, i), ratio);
				}
			}
		} else if (sampleCounter > from.minNumSamples) {
			if (waiting.empty())
				empty = true;
			else
				startFade();
		} else {
			current.voicePitch += from.voicePitchInc;
			from.frame.voicePitch = current.voicePitch;
		}
		return empty ? NULL : &current;
	}
};

class Voice {
	const int sampleRate;
	double cyclePos;
	double noise;

public:
	explicit Voice(int sampleRate): sampleRate(sampleRate), cyclePos(0), noise(0) {}

	double next(const speechPlayer_frame_t &frame) {
		cyclePos = fmod((frame.voicePitch/sampleRate)+cyclePos, 1);
		double voice = (cyclePos*2)-1;
		voice *= frame.voiceAmplitude;
		if (frame.aspirationAmplitude == 0) // most voices; rand() takes a lock on Android
			return voice;
		noise = ((double)rand()/RAND_MAX)+0.75*noise;
		double aspiration = noise*0.2;
		aspiration *= frame.aspirationAmplitude;
		return aspiration+voice;
	}
};

class Resonator {
	const int sampleRate;
	const bool anti;
	double frequency, bandwidth;
	double radius, cosine; // of the bandwidth and the frequency: exp() and cos() cost most of a sample
	double a, b, c;
	double p1, p2;

	void setParams(double newFrequency, double newBandwidth) {
		if (newFrequency == frequency && newBandwidth == bandwidth)
			return;
		if (newBandwidth != bandwidth)
			radius = exp(-PI/sampleRate*newBandwidth);
		if (newFrequency != frequency)
			cosine = cos(PITWO/sampleRate*-newFrequency);
		frequency = newFrequency;
		bandwidth = newBandwidth;
		c = -(radius*radius);
		b = radius*cosine*2.0;
		a = 1.0-b-c;
		if (anti && frequency != 0) {
			a = 1.0/a;
			c *= -a;
			b *= -a;
		}
	}

public:
	explicit Resonator(int sampleRate, bool anti = false): sampleRate(sampleRate), anti(anti), frequency(NAN), bandwidth(NAN),
		radius(0), cosine(0), a(0), b(0), c(0), p1(0), p2(0) {}

	double next(double in, double newFrequency, double newBandwidth) {
		setParams(newFrequency, newBandwidth);
		double out = a*in+b*p1+c*p2;
		p2 = p1;
		p1 = anti ? in : out;
		return out;
	}
};

class Cascade {
	Resonator r1, r2, r3, r4, r5, r6, rN0, rNP;

public:
	explicit Cascade(int sr): r1(sr), r2(sr), r3(sr), r4(sr), r5(sr), r6(sr), rN0(sr, true), rNP(sr) {}

	double next(const speechPlayer_frame_t &frame, double input) {
		input /= 2.0;
		double n0Output = rN0.next(input, frame.cfN0, frame.cbN0);
		double output = fade(input, rNP.next(n0Output, frame.cfNP, frame.cbNP), frame.caNP);
		output = r6.next(output, frame.cf6, frame.cb6);
		output = r5.next(output, frame.cf5, frame.cb5);
		output = r4.next(output, frame.cf4, frame.cb4);
		output = r3.next(output, frame.cf3, frame.cb3);
		output = r2.next(output, frame.cf2, frame.cb2);
		return r1.next(output, frame.cf1, frame.cb1);
	}
};

}

struct speechPlayer {
	FrameQueue frames;
	Voice voice;
	Cascade cascade;

	explicit speechPlayer(int sampleRate): voice(sampleRate), cascade(sampleRate) {}
};

speechPlayer_t *speechPlayer_initialize(int sampleRate) {
	return new speechPlayer(sampleRate);
}

void speechPlayer_queueFrame(speechPlayer_t *player, const speechPlayer_frame_t *frame, unsigned int minFrameDuration, unsigned int fadeDuration) {
	player->frames.add(*frame, minFrameDuration, fadeDuration < 1 ? 1 : fadeDuration);
}

int speechPlayer_synthesize(speechPlayer_t *player, unsigned int sampleCount, sample *sampleBuf) {
	for (unsigned int i = 0; i < sampleCount; ++i) {
		const speechPlayer_frame_t *frame = player->frames.next();
		if (!frame)
			return i;
		double voice = player->voice.next(*frame);
		double out = player->cascade.next(*frame, voice*frame->preFormantGain)*frame->outputGain;
		sampleBuf[i].value = clamp((int)(out*4000), 32000);
	}
	return sampleCount;
}

void speechPlayer_terminate(speechPlayer_t *player) {
	delete player;
}
