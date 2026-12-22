#!/usr/bin/env bash
# Rebuild the legacy ARM64 PRoot launcher, not PRORoot or either external loader.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
jni=$root/app/src/main/jniLibs/arm64-v8a
out=${1:-$jni/libproot.so}
ndk=${ANDROID_NDK_HOME:-${ANDROID_HOME:?Set ANDROID_HOME or ANDROID_NDK_HOME}/ndk/28.0.13004108}
export PATH="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# The same upstream revision as build-proot-loader32-16kb.sh. Only the talloc
# header is needed: link against the library the app ships (SONAME libtalloc.so.2).
rev=4dba3afbf3a63af89b4d9c1a59bf2bda10f4d10f
curl -fsSL "https://codeload.github.com/termux/proot/tar.gz/$rev" -o "$work/proot.tar.gz"
talloc=talloc-2.4.3
curl -fsSL "https://www.samba.org/ftp/talloc/$talloc.tar.gz" -o "$work/talloc.tar.gz"
sha256sum -c <<EOF
de94f648547d1b62431073b82dc99d56ef0ddcef6da022e0dfffe2bf661cc34e  $work/proot.tar.gz
dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd  $work/talloc.tar.gz
44ef39c1e1a18c09f6e4c4b5d6f8bba82d30596598bd155ec162d05c5122ff04  $jni/libproot-loader.so
EOF
tar -C "$work" -xzf "$work/proot.tar.gz"
tar -C "$work" -xzf "$work/talloc.tar.gz" "$talloc/talloc.h"
(
    cd "$work/proot-$rev/src"
    cp "$root/scripts/proot/android-pid-scope.c" path/
    # Android 9 traps statx. Its emulated result must identify the same mount
    # as fstat/lstat. st_rdev identifies a device node, not the filesystem.
    patch --fuzz=0 -p1 <<'PATCH'
--- a/tracee/statx.c
+++ b/tracee/statx.c
@@ -116,2 +116,4 @@
+		state.statx_buf.stx_dev_major = major(stat_buf.st_dev);
+		state.statx_buf.stx_dev_minor = minor(stat_buf.st_dev);
 		state.statx_buf.stx_rdev_major = major(stat_buf.st_rdev);
 		state.statx_buf.stx_rdev_minor = minor(stat_buf.st_rdev);
--- a/tracee/seccomp.c
+++ b/tracee/seccomp.c
@@ -515,4 +515,8 @@
 	case PR_statx:
 	{
+		/* SIGSYS can arrive without a syscall entry stop. Path extensions
+		 * inspect ORIGINAL; a stale linkat/unlinkat there would make
+		 * link2symlink expose its backing symlink to lstat. */
+		save_current_regs(tracee, ORIGINAL);
 		set_result_after_seccomp(tracee, handle_statx_syscall(tracee, true));
 		break;
--- a/extension/ashmem_memfd/ashmem_memfd.c
+++ b/extension/ashmem_memfd/ashmem_memfd.c
@@ -1,2 +1,3 @@
 #include <stdlib.h>
+#include <string.h>
 #include <signal.h>
--- a/GNUmakefile
+++ b/GNUmakefile
@@ -36,2 +36,3 @@
 	path/path.o		\
+	path/android-pid-scope.o	\
 	path/proc.o		\
--- a/path/path.h
+++ b/path/path.h
@@ -94,0 +95,3 @@
+extern bool android_pid_path(const char *path);
+extern ino_t android_pid_scope(const Tracee *tracee, const char *host);
+extern int android_pid_readlink(Tracee *tracee);
--- a/path/path.c
+++ b/path/path.c
@@ -39,2 +39,3 @@
 #include "path/proc.h"
+#include "syscall/sysnum.h"
 #include "extension/extension.h"
@@ -372,3 +373,7 @@
-	/* Canonicalize regarding the new root. */
-	status = canonicalize(tracee, guest_path, deref_final, result, 0);
+	/* Kernel namespace magic links are not ordinary filesystem paths. */
+	bool pid_stat = deref_final && tracee && android_pid_path(user_path) &&
+		(get_sysnum(tracee, ORIGINAL) == PR_statx ||
+		 get_sysnum(tracee, ORIGINAL) == PR_fstatat64 ||
+		 get_sysnum(tracee, ORIGINAL) == PR_newfstatat);
+	status = canonicalize(tracee, guest_path, deref_final && !pid_stat, result, 0);
 	if (status < 0)
@@ -382,0 +388,2 @@
+	if (pid_stat && android_pid_scope(tracee, result))
+		strcpy(result, "/proc");
--- a/syscall/exit.c
+++ b/syscall/exit.c
@@ -338,2 +338,6 @@
 		/* Error reported by the kernel.  */
+		if (syscall_number == PR_readlinkat && (int) syscall_result == -ENOENT) {
+			status = android_pid_readlink(tracee);
+			break;
+		}
 		if ((int) syscall_result < 0)
--- a/extension/link2symlink/link2symlink.c
+++ b/extension/link2symlink/link2symlink.c
@@ -64,2 +64,3 @@
 	char * name;
+	char key[48];
 	const char * l2s_directory;
@@ -80,2 +81,9 @@
+	/* Link emulation renames the source and changes its parent. Never do
+	 * that to a managed package: let the consuming SDK handle unsupported
+	 * links with its own retained-source admission checks. */
+	const char *retained = getenv("PROOT_L2S_RETAINED_ROOT");
+	if (retained && retained[0] == '/' && compare_paths(original, retained) == PATH2_IS_PREFIX)
+		return -EOPNOTSUPP;
+
 	/* Sanity check: directories can't be linked.  */
 	status = lstat(original, &statl);
@@ -111,3 +119,8 @@
 		if (l2s_directory != NULL && l2s_directory[0]) {
-			if (strlen(PREFIX) + strlen(l2s_directory) + (strlen(original) - strlen(name)) + 6 >= PATH_MAX)
+			/* A shared store cannot use the first 999 basenames: many
+			 * independent snapshots are all named database.sqlite. */
+			snprintf(key, sizeof(key), "%llx-%llx", (unsigned long long)statl.st_dev,
+				(unsigned long long)statl.st_ino);
+			name = key;
+			if (strlen(l2s_directory) + 1 + strlen(PREFIX) + strlen(name) + 9 >= PATH_MAX)
 				return -ENAMETOOLONG;
@@ -132,5 +145,8 @@
 		do {
+			if (intermediate_suffix >= 1000)
+				return -EMLINK;
 			sprintf(new_intermediate, "%s%04d", intermediate, intermediate_suffix);
 			intermediate_suffix++;
-		} while ((access(new_intermediate,F_OK) != -1) && (intermediate_suffix < 1000));
+		} while (lstat(new_intermediate, &statl) == 0);
+		if (errno != ENOENT) return -errno;
 		strcpy(intermediate, new_intermediate);
PATCH

    # loader-info.awk needs unstripped symbols. For the pinned external loader
    # above, loader/assembly.S:pokedata_workaround is at _start + 0x460.
    printf '%s\n' '#include <unistd.h>' 'const ssize_t offset_to_pokedata_workaround = 0x460;' > loader/loader-info.c
    CC=aarch64-linux-android26-clang CPPFLAGS="-DARG_MAX=131072 -I$work/$talloc" \
        LDFLAGS="-L$jni -Wl,-z,max-page-size=16384" PROOT_UNBUNDLE_LOADER=/usr/libexec/proot \
        make -j"$(nproc)" -o loader/loader -o loader/loader-m32 -o loader/loader-info.c proot
    grep -qx '#define HAVE_PROCESS_VM' build.h
    grep -qx '#define HAVE_SECCOMP_FILTER' build.h
    llvm-strip proot
    llvm-readelf -lW proot | awk '$1 == "LOAD" { n++; if ($NF != "0x4000") exit 1 } END { if (!n) exit 1 }'
)
install -m 755 "$work/proot-$rev/src/proot" "$out"
sha256sum "$out"
