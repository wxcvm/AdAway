# Android 6.7.6 release readiness — 2026-12-08

Status: candidate preparation only; no release approval. Baseline reviewed: f337be36b74a6632be2d73aa52bc05ea09ddf2d0. [Main CI #847](https://github.com/wxcvm/AdAway/actions/runs/45526160336) passed build, tests and signed ARM64 APK verification; publish steps were skipped by design. [November 25 preview](https://github.com/wxcvm/AdAway/releases/tag/progress-android-20261125.1) is one mainline commit behind. No new device tests were performed in this audit.

## Release gates

- [ ] Resolve distribution permissions for the exact combined Mongoose GPL-2.0-only/commercial and GPL-3.0-or-later derived binary; see THIRD_PARTY_LICENSES.md. Notices alone do not resolve compatibility. Check full dependency inventory and corresponding source.
- [ ] Review and integrate #142, #144, #145 (shared string resources), then rerun combined UI/navigation/locale regressions. Keep existing routes, features and defaults.
- [ ] #146: use an isolated test package on two physical devices; test Wi-Fi and hotspot separately with scope off/on/off, independent HTTP/HTTPS ports unchanged, management port not accessible from LAN, expected Root proxy-mode behavior, and verified HTTPS trust. [Existing CI](https://github.com/wxcvm/AdAway/actions/runs/47041961859) proves same-host TCP only.
- [ ] Android 17 physical reboot: verify the chosen IPv4/IPv6 listener addresses recover, each configured socket accepts traffic, no duplicate instance, actual HTTP/HTTPS receipt and certificate trust. See docs/boot-listener-readiness.md.
- [ ] Stable in-place upgrade from the published package: same package ID, signer, increasing versionCode, settings/rules/database/certificates retained; verify fresh install, rollback/recovery behavior and preview opt-out.
- [ ] Decide explicit stable architecture scope. Existing stable CI builds ARM64 only; preview builds ARM64, x86_64 and riscv64. For a three-ABI release, wire all three through signed stable artifact verification and the immutable artifact-map contract in docs/android-abi-updates.md. Keep the legacy ARM64 top-level fields and filename; do not publish an incomplete multi-ABI manifest. Native device runtime evidence is separate from cross-compilation.
- [ ] Produce a candidate at the integrated SHA; record checks, APK digest, signature fingerprint, manifest, source commit and release notes. Test immutable downloads and stable/preview selection, then approve publication explicitly.

## Independent experiments

#97 libwebsockets remains NO-GO: Windows forward response 4018/4096 bytes. Do not switch production on benchmark-only evidence. Track complete core parity with the Windows repository separately. No removal of existing functionality is proposed.

## Publication

Ordinary master pushes must remain build-only. Do not push v* tags, preview/release-* branches or dispatch publishing workflows during candidate preparation. The public stable pointer android-latest and opt-in android-preview are separate. Preserve package com.wxcvm.Adaway and production signer. Candidate version number follows the existing version generator; do not claim a date or completed release from CI alone.

Record exact commit, build run, artifacts, manual device evidence and reviewer approval before release. An unchecked item is not a pass.
