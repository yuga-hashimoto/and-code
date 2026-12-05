#!/usr/bin/env bash
# Source in CI device runners after selecting and validating the emulator.
# "pm path" exits 1 for an absent package as well as on ADB failure. A
# successful "pm list packages" query can distinguish those cases.
play_require_fresh_package() {
  local package="$1" serial="$2" installed line
  shift 2
  if ! installed="$("$@" shell pm list packages "$package" | tr -d '\r')"; then
    die "Unable to query whether $package is already installed on $serial"
  fi
  [ -n "$installed" ] || return 0

  # The package-manager filter matches substrings. Refuse only the exact
  # package name, and reject unexpected output before mutating the device.
  while IFS= read -r line; do
    if [ "$line" = "package:$package" ]; then
      die "Refusing to install: $package is already installed on $serial; existing app data is preserved"
    fi
    [[ "$line" =~ ^package:[a-zA-Z0-9_.]+$ ]] ||
      die "Unable to query whether $package is already installed on $serial: unexpected package list"
  done <<< "$installed"
}
