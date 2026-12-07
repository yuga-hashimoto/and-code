# QEMU dependency source inventory (research only)

The Play x86_64 fallback contains a repackaged Termux QEMU executable and the transitive
native-library closure. The table maps each original ELF to a hash-verified package in
`runtime_tools/play-qemu-experiment.lock.json`: original payload contents were compared by
SHA-256 before SONAME and dependency rewriting. The renamed output is produced by
`scripts/prepare_play_qemu_native_libs.py`; Android system libraries are excluded. The
shipped-name column is assigned while walking the dependency graph from `qemu-x86_64`, so it
depends on the locked package contents and must be checked against the built APK with
`python3 scripts/check_play_native_sources.py --apk <play-apk>`. That check also opens every deb
in `build/play-qemu-downloads`, verifies its SHA-256 against the lock, and derives which package
owns each original ELF; an inventory row whose package does not own its listed ELF fails. The deb
cache is mandatory for a normal CLI/CI run: a missing, empty, partial or hash-mismatched cache
fails closed instead of falling back to inventory-only ownership. `--skip-payload-check` skips
only the generated-payload mapping and reports it as SKIP/UNVERIFIED; it is not a PASS for the
QEMU mapping and does not relax the deb ownership check.

For a cold build, the download script tries the primary Termux repository, then a fixed
[Termux-listed mirror](https://github.com/termux/termux-tools) if the primary package is unavailable.
Both use HTTPS and same-host redirects only. Every archive still has to match the original SHA-256;
a bad response or cache entry cannot substitute different package bytes. A December 6, 2026
cold-cache run retrieved and verified all 22 locked packages without changing versions or hashes.
This is a retrieval check, not a build of the debs from source and not an archival guarantee.

## Verified QEMU package origin

The locked x86_64 `qemu-user-x86-64_1:11.1.3_x86_64.deb` was checked against the
[Termux production build](https://github.com/termux/termux-packages/actions/runs/41238703377/job/124647829006)
at `cdab6476f68404ef5217ba8effdf4a4cb946fd2a`. The build's
[checksum artifact](https://github.com/termux/termux-packages/actions/runs/41238703377/artifacts/13056359492)
ZIP matched the workflow-reported SHA-256
`f6310278881dea6918890f4cbe728b53684154245c52f44eb939100417f3796b`. Its checksum
entry and the downloaded DEB both matched the repository lock:
`7f72dcec852bb19fe273897127dfada565980f874119d5c53885396ee4c6c076`. The original
extracted `qemu-x86_64` SHA-256 was
`9f6b0f0d3770a78714e11ffb60fb10fcdbcbdbe54323b6443c8d414884bb71e2`.

The [upstream QEMU 11.1.3 source tarball](https://download.qemu.org/qemu-11.1.3.tar.xz)
matched the [production recipe](https://github.com/termux/termux-packages/tree/cdab6476f68404ef5217ba8effdf4a4cb946fd2a/packages/qemu-system-x86-64-headless)
checksum `5a8289c7940dc77d3873c81a6c29ba3afe1446fc9d36e77fa1658cdbecb84b22`. All
43 package-directory entries, including the patch and helper tree object IDs, match the
QEMU recipe at the inventory snapshot below. This identifies a source and recipe for the
binary but does not reconstruct the historical build environment or rebuild QEMU.

Three original dependency ELFs were independently reproduced from source twice each and
compared byte-for-byte against the corresponding hash-locked archives, before AndCode's
SONAME and dependency rewriting:

| Original ELF | SHA-256 reproduced |
|---|---|
| `libffi.so` | `bddc95f154de69e920d668320c5a3389816866d9fc811ccbb33169f1372f1b08` |
| `liblzma.so.5.8.4` | `1323ac033c459467b6365adea8eeee3af52d84f4b9a397dcc5e5cbfdc426e04c` |
| `libpixman-1.so` | `77c7a6bd71f17bc9ab4bd240a526d5e2afb1111fdf749796afe3d7f4ec151c14` |

This is evidence for those three ELFs, not exact DEB reproduction, an independent
rebuild of QEMU and its full dependency set, or a complete corresponding-source offer.

## Locked package inventory

The linked recipes are from one immutable Termux tree snapshot and declare versions matching
the locked package versions, including package revisions. The
[`libdw` subpackage](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libelf/libdw.subpackage.sh)
uses the `libelf` parent recipe; the
[`qemu-user-x86-64` subpackage](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/qemu-system-x86-64-headless/qemu-user-x86-64.subpackage.sh)
uses the QEMU parent recipe.
The license column is **recipe metadata for the package**, not a legal determination for the
specific ELF. Some recipes cover multiple components or offer multiple licenses. For dependencies
not verified above, the snapshot's recipes remain candidates; patches, compiler and build
provenance still need verification. In particular, `libandroid-support` uses two source archives;
a single source URL or license file would be incomplete. The package SHA-256 in the lock protects
binary integrity but does not prove corresponding source.

| Locked package | Version | Original ELF names | Shipped Android name(s) | Candidate recipe | Recipe license metadata |
|---|---|---|---|---|---|
| `argp` | `1.5.0-1` | `libargp.so` | `libandq09.so` | [argp](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/argp/build.sh) | LGPL-2.1 |
| `glib` | `2.90.2` | `libglib-2.0.so.0,libgmodule-2.0.so.0` | `libandq02.so,libandq04.so` | [glib](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/glib/build.sh) | LGPL-2.1 |
| `libandroid-shmem` | `0.7` | `libandroid-shmem.so` | `libandq00.so` | [libandroid-shmem](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libandroid-shmem/build.sh) | BSD 3-Clause |
| `libandroid-support` | `29-1` | `libandroid-support.so` | `libandq06.so` | [libandroid-support](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libandroid-support/build.sh) | Apache-2.0, MIT |
| `libbz2` | `1.0.8-8` | `libbz2.so.1.0` | `libandq12.so` | [libbz2](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libbz2/build.sh) | BSD |
| `libdw` | `0.197` | `libdw.so.1` | `libandq01.so` | [libelf](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libelf/build.sh) | GPL-2.0 |
| `libelf` | `0.197` | `libelf.so.1` | `libandq07.so` | [libelf](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libelf/build.sh) | GPL-2.0 |
| `libffi` | `3.8.2` | `libffi.so` | `libandq22.so` | [libffi](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libffi/build.sh) | MIT |
| `libgmp` | `6.3.0-2` | `libgmp.so` | `libandq21.so` | [libgmp](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libgmp/build.sh) | LGPL-3.0 |
| `libgnutls` | `3.8.14` | `libgnutls.so` | `libandq03.so` | [libgnutls](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libgnutls/build.sh) | LGPL-2.1, GPL-3.0 |
| `libiconv` | `1.19.1` | `libiconv.so` | `libandq13.so` | [libiconv](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libiconv/build.sh) | LGPL-2.1, GPL-3.0 |
| `libidn2` | `2.3.8-1` | `libidn2.so` | `libandq16.so` | [libidn2](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libidn2/build.sh) | LGPL-3.0, GPL-2.0, GPL-3.0 |
| `liblzma` | `5.8.4` | `liblzma.so.5` | `libandq11.so` | [liblzma](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/liblzma/build.sh) | LGPL-2.1, GPL-2.0, GPL-3.0 |
| `libnettle` | `4.0+really3.10.2` | `libhogweed.so.6,libnettle.so.8` | `libandq19.so,libandq20.so` | [libnettle](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libnettle/build.sh) | GPL-2.0, LGPL-3.0 |
| `libpixman` | `0.46.4-1` | `libpixman-1.so` | `libandq05.so` | [libpixman](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libpixman/build.sh) | MIT |
| `libtasn1` | `4.21.0` | `libtasn1.so` | `libandq18.so` | [libtasn1](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libtasn1/build.sh) | LGPL-2.1 |
| `libunistring` | `1.5` | `libunistring.so` | `libandq17.so` | [libunistring](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/libunistring/build.sh) | LGPL-3.0, GPL-2.0 |
| `p11-kit` | `0.26.6` | `libp11-kit.so` | `libandq15.so` | [p11-kit](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/p11-kit/build.sh) | BSD 3-Clause |
| `pcre2` | `10.49` | `libpcre2-8.so` | `libandq14.so` | [pcre2](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/pcre2/build.sh) | BSD 3-Clause |
| `qemu-user-x86-64` | `1:11.1.3` | `qemu-x86_64` | `libandqemu.so` | [qemu-system-x86-64-headless](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/qemu-system-x86-64-headless/build.sh) | GPL-2.0 |
| `zlib` | `1.4` | `libz.so.1` | `libandq08.so` | [zlib](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/zlib/build.sh) | ZLIB |
| `zstd` | `1.6.0` | `libzstd.so.1` | `libandq10.so` | [zstd](https://github.com/termux/termux-packages/blob/1dc30cb612ec83c50f8679c0322deae0c304e758/packages/zstd/build.sh) | GPL-2.0 |

Before distribution, determine the applicable license and copyright notices for each shipped
component, preserve complete corresponding source including build scripts and patches where
required, and verify any relinking obligations. This inventory is not a source offer and does not
establish license compliance. QEMU, OpenCode/Bun and Alpine obligations are tracked separately in
`REMAINING_TASKS.md`.
