# Contributing to eSpeak NG Advanced

Thank you for your interest in contributing. This project is a fork of [espeak-ng/espeak-ng](https://github.com/espeak-ng/espeak-ng) that makes eSpeak NG an Android text-to-speech engine for screen reader users, with an NVDA add-on built from the same engine.

## Ways to Contribute

- **Bug reports** - Use the [bug report template](.github/ISSUE_TEMPLATE/bug_report.md)
- **Feature requests** - Use the [feature request template](.github/ISSUE_TEMPLATE/feature_request.md)
- **Code contributions** - Fork, branch, and open a PR
- **Translations** - Help translate the UI via [Transifex](https://www.transifex.com/espeak-ng/espeak-ng-android/)
- **Testing** - Try new releases on your phone or in NVDA and report what goes wrong

## Development Setup

### Prerequisites
- JDK 17 (Temurin recommended)
- Android SDK (compileSdk 37)
- NDK 30.0.16248370
- CMake 3.22.1
- Git

### Building
```bash
cd android
./gradlew assembleDebug
```

### Running Tests
```bash
# JVM unit tests, no device needed (60 classes)
./gradlew testDebugUnitTest

# Device tests on a connected phone or emulator (36 classes).
# They uninstall the app when they finish, so back up your settings first.
./gradlew connectedAndroidTest
```

## Code Style

### Java/Kotlin
- Follow [Google Java Style Guide](https://google.github.io/styleguide/javaguide.html)
- Use 4-space indentation

### C/C++ (JNI layer)
- Follow the existing code style in `android/jni/`
- Use `-O3` only for Release builds (see `android/jni/CMakeLists.txt`)
- New `native` methods are exported automatically: `android/jni/ttsespeak.map` exports every `Java_*` function and hides the rest

### Native Library (libespeak-ng)
- Fixes that help every eSpeak NG user belong upstream, at [espeak-ng/espeak-ng](https://github.com/espeak-ng/espeak-ng), as well
- This fork carries its own engine changes (Indian languages, stylized letters, script-language switching, safety fixes); keep each one small and covered by a test

## Pull Request Process

1. **Fork** the repository and create a feature branch
2. **Write tests** for new functionality (JVM unit tests in `android/test/` or instrumentation tests in `android/eSpeakTests/`)
3. **Ensure CI passes** - all builds and tests must succeed
4. **Update documentation** - README.md, and a short, user-facing line under `Unreleased` at the top of ChangeLog.md
5. **Keep commits focused** - one logical change per commit
6. **Reference issues** - use `Fixes #123` or `Closes #123` in commit messages

### PR Requirements
- [ ] Debug and Release builds pass
- [ ] Unit tests pass (`./gradlew testDebugUnitTest`)
- [ ] Device tests pass (`./gradlew connectedAndroidTest`)
- [ ] No new warnings in CI
- [ ] ChangeLog.md updated
- [ ] Documentation updated if user-facing changes

## NVDA Parity Rule

**Critical**: every non-Indian voice must sound exactly as eSpeak NG does in NVDA. A change that affects synthesis must:
- leave `PipelineSnapshotTest` unchanged for non-Indian voices (diff two runs)
- sit behind an opt-in setting that is off by default, if it changes what those voices say
- change Indian voices only on purpose

## Voice Data Changes

Voice data comes from `dictsource/` and `phsource/`. To update:
1. Edit the source files
2. Run `./gradlew assembleDebug`; CMake rebuilds `espeak-ng-data/` automatically
3. Check the result with `PipelineSnapshotTest`
4. If the language is in `dictsource/better/`, regenerate its Better pronunciation copy (see that folder's README)

## Architecture Notes

See [CLAUDE.md](CLAUDE.md) for architecture, build configuration and common workflows, and the [README](README.md#nvda-add-on) for building the NVDA add-on.

## License

By contributing, you agree that your contributions will be licensed under:
- GPL v3 or later (main codebase)
- BSD 2-Clause (getopt compatibility code)
- CC BY-SA 4.0 (Hinglish/Urdu datasets)

## Code of Conduct

Please read our [Code of Conduct](CODE_OF_CONDUCT.md) before participating.

## Questions?

- Open a [discussion](https://github.com/animeshahilya/espeak-ng/discussions)
- Check existing [issues](https://github.com/animeshahilya/espeak-ng/issues)