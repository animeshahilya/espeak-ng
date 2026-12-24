# Security Policy

## Supported Versions

| Version | Supported          |
| ------- | ------------------ |
| Latest release | :white_check_mark: |
| Previous release | :white_check_mark: (security fixes only) |

## Reporting a Vulnerability

**Please do not report security vulnerabilities through public GitHub issues.**

Instead, report them privately via:

1. **GitHub Security Advisories** - Use the "Report a vulnerability" tab on the [Security page](https://github.com/animeshahilya/espeak-ng/security/advisories)
2. **Email** - Send details to the maintainer (see GitHub profile)

### What to Include
- Description of the vulnerability
- Steps to reproduce
- Potential impact
- Suggested fix (if any)
- Whether you've disclosed it elsewhere

## Response Timeline

- **Acknowledgment**: Within 48 hours
- **Initial assessment**: Within 7 days
- **Fix timeline**: Depends on severity; critical issues targeted within 30 days

## Security Considerations

The Android app:
- Never uses the network to speak. The `INTERNET` permission is used only to list, play samples of, download and update natural voices (from `huggingface.co`, `github.com` and `rhasspy.github.io`) and to check for app updates (`raw.githubusercontent.com`)
- Makes both update checks by itself, at most once a day; the voice check runs only if you have downloaded voices
- Checks every downloaded voice file against its catalog checksum before use; voices come only from hosts named in the voice list built into the app
- Has no permission to install apps: updates are downloaded in the browser, from GitHub only, and installed by Android
- Bundles every eSpeak NG language in the APK; language data is never downloaded
- Keeps voice data and settings in device-protected storage (Direct Boot compatible)
- Keeps what it reads only for Recent speech: in memory, for 5 minutes, and only while its Quick Settings tile is added
- Runs native code via JNI and exports only its JNI entry points (`ttsespeak.map`)
- Uses `minifyEnabled true` with explicit `-keep` rules for JNI entry points

The NVDA add-on:
- Uses the network only for natural voices: the same voice files, and the ONNX Runtime library from `api.nuget.org`
- Checks each voice file against its catalog checksum, and the library against a fixed SHA-256, before use
- Keeps its voices and settings in its own folder in NVDA's configuration, apart from NVDA's built-in eSpeak NG

## Disclosure Policy

We follow [Coordinated Vulnerability Disclosure](https://en.wikipedia.org/wiki/Coordinated_vulnerability_disclosure). We will:
1. Confirm receipt
2. Investigate and validate
3. Develop and test a fix
4. Release a patched version
5. Publish a security advisory (with credit to reporter if desired)

## Scope

This policy covers:
- The Android app (`android/` directory)
- The NVDA add-on (`nvda-addon/` directory)
- The bundled `libespeak-ng` native library
- Build infrastructure (Gradle, GitHub Actions)

Upstream `espeak-ng` core library issues should be reported to [espeak-ng/espeak-ng](https://github.com/espeak-ng/espeak-ng/security).
