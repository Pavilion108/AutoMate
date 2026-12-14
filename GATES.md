# Gates: Beehive regularization (7-day window)

OWNS: app/src/main/java/com/automate/**, app/src/test/**, scripts/**, GATES.md

Scope: Add user-approved, voice-prompted Beehive attendance regularization for Absent/Half Day days in the 7-day window, with full-day Time-Out adjustment, location-name remark suffix, preview, and SOAP submit.

- [x] G1: pure time/remark/filter calculations pass unit tests
  CHECK: ./gradlew testReleaseUnitTest --tests com.automate.engine.RegularizationCalcTest
  EXPECT: BUILD SUCCESSFUL
  EVIDENCE: automatic-evidence=v1; definition-sha256=f477aaf3212f79c0edbf90d4ed3ff52658d214ebdcb61ee05959dad07373d64f; exit=0; EXPECT=matched; output-sha256=2bae8bd659f96e95208844e00447bd895b8e54055b85c07e4f5ee064c8c32e6d; output-bytes=2405; shell=/bin/sh; cwd=/home/polzovatel/AutoMate; path=059b306c0cc6/14 entries

- [x] G2: release APK builds with the new feature
  CHECK: ./gradlew assembleRelease
  EXPECT: BUILD SUCCESSFUL
  EVIDENCE: automatic-evidence=v1; definition-sha256=410084309dede744acc8ae2aaca1ff966f2c5584161e01846d3488a079c5a480; exit=0; EXPECT=matched; output-sha256=645c35c866a72685bde7356a799ea09d8a14f21998ee3fefe70adeb9241d2280; output-bytes=3769; shell=/bin/sh; cwd=/home/polzovatel/AutoMate; path=059b306c0cc6/14 entries

- [x] G3: SOAP contract, filter, and wiring invariants are present
  CHECK: node scripts/verify_regularization_wiring.mjs
  EXPECT: WIRING OK
  EVIDENCE: automatic-evidence=v1; definition-sha256=004f6b6e76fbbf8997268722bab4c285fc7df59bc944d434589c2878bf14c2bb; exit=0; EXPECT=matched; output-sha256=0055b0b7c555dbae208a8c937397a7a09f330eaada876350ced59711ebd5be22; output-bytes=10; shell=/bin/sh; cwd=/home/polzovatel/AutoMate; path=059b306c0cc6/14 entries

- [x] G4: release APK installs, launches, and opens the regularization screen without a fatal exception
  CHECK: node scripts/verify_regularization_install.mjs
  EXPECT: INSTALL+LAUNCH OK
  EVIDENCE: automatic-evidence=v1; definition-sha256=c112d27ef44c8f3a6041e7212ecf083e56cdf207ebc1bf160130ea7303f811d7; exit=0; EXPECT=matched; output-sha256=840d3b975c05ef999ac8332cc4f0740f1499e32d35c7e4418f78fa6d98c49a6b; output-bytes=85; shell=/bin/sh; cwd=/home/polzovatel/AutoMate; path=059b306c0cc6/14 entries

- [x] G5: this ledger lints clean
  CHECK: node /home/polzovatel/.config/opencode/skills/unlazy/scripts/gate-lint.mjs GATES.md
  EXPECT: LINT OK
  EVIDENCE: automatic-evidence=v1; definition-sha256=985300d16ef042ba312600d2eb85a751e2b59ce27455d4f81ce8a995ef480946; exit=0; EXPECT=matched; output-sha256=7b1bdcf4069943c35c16cd0e4711984b38fa5e73cf15280caadefc49205318d0; output-bytes=150; shell=/bin/sh; cwd=/home/polzovatel/AutoMate; path=059b306c0cc6/14 entries

- [x] G6: live read-only preview confirms the thresholds and the official payload
  EVIDENCE: 2026-12-06 GetAttendanceFinalDayStatus(userid=176, DailyattendanceID=82856, 01/12/2026 11:07 AM-07:41 PM, Regularize) => IsError=false, finalDayStatus=Present, totalWorkingHours=08:34; out-of-window date rejected with the documented 7-day error
