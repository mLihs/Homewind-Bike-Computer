# ride-control (copy)

Kotlin sources of [mLihs/homewind-ride-controler-lib](https://github.com/mLihs/homewind-ride-controler-lib)
(`kotlin/core`, `kotlin/obc`, `kotlin/zwift`, `kotlin/android`), Homewind's own code. The app compiles them as
extra source folders (`app/build.gradle.kts`), so the library's own Gradle build is not needed.

- `UPSTREAM` holds the library commit the copy comes from.
- Do not edit the files here. Fix bugs in the library and copy again with
  `tools/sync-ride-control.sh <library checkout>`.
- A copy instead of a git submodule: the library repo is private, and the CI checkout could not
  read a submodule without an extra token. A submodule can replace this folder later without
  changing the build (same paths).
