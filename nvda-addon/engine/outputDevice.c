/*
 * Copyright (C) 2026 animeshahilya
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 */

/*
 * Tells the driver when the sound device it plays on may have changed.
 *
 * NVDA's own player notices that by itself and opens the new device, but it
 * keeps the stream it had on the old one (WasapiPlayer::open(true) overwrites
 * its pointers without releasing them, NVDA issue 21374). Headphones that come
 * back while that stream exists refuse every new one, so NVDA and other
 * programs stay silent. The driver (_Player) therefore gives up its player
 * before NVDA's code gets to reopen it, and makes a new one.
 */

#define COBJMACROS
#include <windows.h>
#include <mmdeviceapi.h>

#define NV_API __declspec(dllexport)

/* No Windows library has these for C. */
static const GUID ENUMERATOR_CLASS = {0xbcde0395, 0xe52f, 0x467c, {0x8e, 0x3d, 0xc4, 0x57, 0x92, 0x91, 0x69, 0x2e}};
static const GUID ENUMERATOR = {0xa95664d2, 0x9614, 0x4f35, {0xa7, 0x46, 0xde, 0x8d, 0xb6, 0x36, 0x17, 0xe6}};
static const GUID NOTIFICATION_CLIENT = {0x7991eec9, 0x7e89, 0x4d85, {0x83, 0x90, 0x6c, 0x70, 0x3c, 0xec, 0x60, 0xc0}};

static volatile LONG changes;
static SRWLOCK chosen_lock = SRWLOCK_INIT;
static wchar_t chosen[256];      /* the device chosen in NVDA's settings, "" for the default */
static int chosen_active;        /* it is there, so the default device does not matter */
static wchar_t fallback[256];    /* the default device */
static IMMDeviceEnumerator *devices; /* kept, with its registration, until NVDA exits */

static void device_changed(void)
{
	InterlockedIncrement(&changes);
	WakeByAddressAll((void *)&changes);
}

static HRESULT STDMETHODCALLTYPE query(IMMNotificationClient *self, REFIID id, void **object)
{
	if (IsEqualIID(id, &IID_IUnknown) || IsEqualIID(id, &NOTIFICATION_CLIENT)) {
		*object = self;
		return S_OK;
	}
	*object = NULL;
	return E_NOINTERFACE;
}

static ULONG STDMETHODCALLTYPE keep(IMMNotificationClient *self)
{
	(void)self;
	return 1; /* static */
}

static HRESULT STDMETHODCALLTYPE on_state(IMMNotificationClient *self, LPCWSTR id, DWORD state)
{
	(void)self;
	int matters = 0;
	if (id == NULL) return S_OK;
	AcquireSRWLockExclusive(&chosen_lock);
	if (chosen[0] != 0 && wcscmp(id, chosen) == 0) {
		chosen_active = (state == DEVICE_STATE_ACTIVE);
		matters = 1;
	} else if (!chosen_active && wcscmp(id, fallback) == 0) {
		matters = 1; /* it goes before Windows names another, or is back as the only one */
	}
	ReleaseSRWLockExclusive(&chosen_lock);
	if (matters) device_changed();
	return S_OK;
}

static HRESULT STDMETHODCALLTYPE on_default(IMMNotificationClient *self, EDataFlow flow, ERole role, LPCWSTR id)
{
	(void)self;
	if (flow != eRender || role != eConsole) return S_OK;
	AcquireSRWLockExclusive(&chosen_lock);
	lstrcpynW(fallback, id != NULL ? id : L"", 256);
	int matters = !chosen_active;
	ReleaseSRWLockExclusive(&chosen_lock);
	if (matters) device_changed();
	return S_OK;
}

static HRESULT STDMETHODCALLTYPE on_device(IMMNotificationClient *self, LPCWSTR id)
{
	(void)self; (void)id;
	return S_OK;
}

static HRESULT STDMETHODCALLTYPE on_property(IMMNotificationClient *self, LPCWSTR id, const PROPERTYKEY key)
{
	(void)self; (void)id; (void)key;
	return S_OK;
}

static IMMNotificationClientVtbl client_table = {
	query, keep, keep, on_state, on_device, on_device, on_default, on_property
};
static IMMNotificationClient client = { &client_table };

/* Starts watching for a player on the device named (its endpoint id; anything
 * else means the default device). 0, or the error. One thread at a time. */
NV_API long nv_watch_output(const wchar_t *device)
{
	HRESULT hr = S_OK;
	if (devices == NULL) {
		IMMDeviceEnumerator *made = NULL;
		hr = CoCreateInstance(&ENUMERATOR_CLASS, NULL, CLSCTX_ALL, &ENUMERATOR, (void **)&made);
		if (FAILED(hr)) return hr;
		hr = IMMDeviceEnumerator_RegisterEndpointNotificationCallback(made, &client);
		if (FAILED(hr)) {
			IMMDeviceEnumerator_Release(made);
			return hr;
		}
		devices = made;
	}
	DWORD state = 0;
	IMMDevice *found = NULL;
	if (device != NULL && device[0] != 0 && SUCCEEDED(IMMDeviceEnumerator_GetDevice(devices, device, &found))) {
		if (FAILED(IMMDevice_GetState(found, &state))) state = 0;
		IMMDevice_Release(found);
	}
	wchar_t *id = NULL;
	if (SUCCEEDED(IMMDeviceEnumerator_GetDefaultAudioEndpoint(devices, eRender, eConsole, &found))) {
		if (FAILED(IMMDevice_GetId(found, &id))) id = NULL;
		IMMDevice_Release(found);
	}
	AcquireSRWLockExclusive(&chosen_lock);
	lstrcpynW(fallback, id != NULL ? id : L"", 256);
	lstrcpynW(chosen, device != NULL ? device : L"", 256);
	chosen_active = (state == DEVICE_STATE_ACTIVE);
	ReleaseSRWLockExclusive(&chosen_lock);
	CoTaskMemFree(id);
	return S_OK;
}

/* Goes up with every change; nv_wait_output_change returns once it is not `seen`. */
NV_API long nv_output_changes(void)
{
	return changes;
}

NV_API long nv_wait_output_change(long seen)
{
	while (changes == seen) WaitOnAddress(&changes, &seen, sizeof(seen), INFINITE);
	return changes;
}

/* Counts as a change: ends the waits, and lets a test act a lost device. */
NV_API void nv_output_changed(void)
{
	device_changed();
}
