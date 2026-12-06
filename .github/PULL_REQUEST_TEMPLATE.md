## Summary

<!-- Briefly describe what this pull request changes and why. -->

## Related Issues

<!-- Link related issues, e.g. Closes #123 -->

## Type of Change

- [ ] Bug fix (`fix`)
- [ ] New feature (`feat`)
- [ ] Documentation (`docs`)
- [ ] Refactoring (`refactor`)
- [ ] Tests (`test`)
- [ ] CI / Build / Chore (`ci`, `build`, `chore`)

## Verification

- [ ] `./gradlew detekt spotlessCheck`
- [ ] `./gradlew :app:lintGithubDebug`
- [ ] `./gradlew :app:testGithubDebugUnitTest`
- [ ] `./gradlew :app:assembleGithubDebug`
- [ ] Verified on a physical Android device or emulator (if applicable)

## Checklist

- [ ] Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/)
- [ ] Updated all `values-*/strings.xml` files if user-facing strings changed (passes `i18n-check`)
- [ ] Updated relevant docs (`README.md`, `docs/`, etc.) if behavior changed
- [ ] Included before/after screenshots or screen recordings for UI changes
