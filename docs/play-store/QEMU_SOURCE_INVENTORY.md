# QEMU dependency source inventory (research only)

The Play x86_64 fallback contains a repackaged Termux QEMU executable and the transitive
native-library closure. The table maps each original ELF to a hash-verified package in
`runtime_tools/play-qemu-experiment.lock.json`: original payload contents were compared by
SHA-256 before SONAME and dependency rewriting. The renamed output is produced by
`scripts/prepare_play_qemu_native_libs.py`; Android system libraries are excluded.

The linked recipes are from one immutable Termux tree snapshot and declare versions matching
the locked package versions, including package revisions. The
[`libdw` subpackage](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libelf/libdw.subpackage.sh)
uses the `libelf` parent recipe; the
[`qemu-user-x86-64` subpackage](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/qemu-system-x86-64-headless/qemu-user-x86-64.subpackage.sh)
uses the QEMU parent recipe.
The license column is **recipe metadata for the package**, not a legal determination for the
specific ELF. Some recipes cover multiple components or offer multiple licenses. The snapshot is
a candidate recipe, not evidence that it built these exact binaries: patches, compiler and build
provenance still need verification. In particular, `libandroid-support` uses two source archives;
a single source URL or license file would be incomplete. The package SHA-256 in the lock protects
binary integrity but does not prove corresponding source.

| Locked package | Version | Original ELF names | Candidate recipe | Recipe license metadata |
|---|---|---|---|---|
| `argp` | `1.5.0-1` | `libargp.so` | [argp](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/argp/build.sh) | LGPL-2.1 |
| `glib` | `2.90.2` | `libglib-2.0.so.0,libgmodule-2.0.so.0` | [glib](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/glib/build.sh) | LGPL-2.1 |
| `libandroid-shmem` | `0.7` | `libandroid-shmem.so` | [libandroid-shmem](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libandroid-shmem/build.sh) | BSD 3-Clause |
| `libandroid-support` | `29-1` | `libandroid-support.so` | [libandroid-support](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libandroid-support/build.sh) | Apache-2.0, MIT |
| `libbz2` | `1.0.8-8` | `libbz2.so.1.0` | [libbz2](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libbz2/build.sh) | BSD |
| `libdw` | `0.197` | `libdw.so.1` | [libelf](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libelf/build.sh) | GPL-2.0 |
| `libelf` | `0.197` | `libelf.so.1` | [libelf](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libelf/build.sh) | GPL-2.0 |
| `libffi` | `3.8.2` | `libffi.so` | [libffi](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libffi/build.sh) | MIT |
| `libgmp` | `6.3.0-2` | `libgmp.so` | [libgmp](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libgmp/build.sh) | LGPL-3.0 |
| `libgnutls` | `3.8.14` | `libgnutls.so` | [libgnutls](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libgnutls/build.sh) | LGPL-2.1, GPL-3.0 |
| `libiconv` | `1.19.1` | `libiconv.so` | [libiconv](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libiconv/build.sh) | LGPL-2.1, GPL-3.0 |
| `libidn2` | `2.3.8-1` | `libidn2.so` | [libidn2](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libidn2/build.sh) | LGPL-3.0, GPL-2.0, GPL-3.0 |
| `liblzma` | `5.8.4` | `liblzma.so.5` | [liblzma](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/liblzma/build.sh) | LGPL-2.1, GPL-2.0, GPL-3.0 |
| `libnettle` | `4.0+really3.10.2` | `libhogweed.so.6,libnettle.so.8` | [libnettle](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libnettle/build.sh) | GPL-2.0, LGPL-3.0 |
| `libpixman` | `0.46.4-1` | `libpixman-1.so` | [libpixman](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libpixman/build.sh) | MIT |
| `libtasn1` | `4.21.0` | `libtasn1.so` | [libtasn1](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libtasn1/build.sh) | LGPL-2.1 |
| `libunistring` | `1.5` | `libunistring.so` | [libunistring](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libunistring/build.sh) | LGPL-3.0, GPL-2.0 |
| `p11-kit` | `0.26.6` | `libp11-kit.so` | [p11-kit](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/p11-kit/build.sh) | BSD 3-Clause |
| `pcre2` | `10.49` | `libpcre2-8.so` | [pcre2](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/pcre2/build.sh) | BSD 3-Clause |
| `qemu-user-x86-64` | `1:11.1.3` | `qemu-x86_64` | [qemu-system-x86-64-headless](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/qemu-system-x86-64-headless/build.sh) | GPL-2.0 |
| `zlib` | `1.4` | `libz.so.1` | [zlib](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/zlib/build.sh) | ZLIB |
| `zstd` | `1.6.0` | `libzstd.so.1` | [zstd](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/zstd/build.sh) | GPL-2.0 |

Before distribution, determine the applicable license and copyright notices for each shipped
component, preserve complete corresponding source including build scripts and patches where
required, and verify any relinking obligations. This inventory is not a source offer and does not
establish license compliance. QEMU, OpenCode/Bun and Alpine obligations are tracked separately in
`REMAINING_TASKS.md`.
