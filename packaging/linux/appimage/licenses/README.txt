The AppImage runtime

An icepdf AppImage starts with the AppImage type 2 runtime, the small program that mounts the image
and starts the viewer. It's used unmodified, as released:

  type2-runtime 20251108, MIT licence (type2-runtime-LICENSE.txt)
  source: https://github.com/AppImage/type2-runtime/tree/20251108
          (commit dd6cebedcbddde9c82f89b011e8e1d40b6e43868)

The runtime is linked statically with:

  libfuse 3.15.0, LGPL-2.1 (libfuse-LGPL-2.1.txt), with the patch in the runtime's
      patches/libfuse/mount.c.diff; https://github.com/libfuse/libfuse/releases/tag/fuse-3.15.0
  squashfuse 0.5.2, BSD-2-Clause (squashfuse-LICENSE.txt); https://github.com/vasi/squashfuse
  zstd, BSD-3-Clause (zstd-LICENSE.txt); https://github.com/facebook/zstd
  zlib, zlib licence (zlib-LICENSE.txt); https://github.com/madler/zlib
  mimalloc, MIT (mimalloc-LICENSE.txt); https://github.com/microsoft/mimalloc
  musl libc, MIT (musl-COPYRIGHT.txt); https://musl.libc.org

The runtime's scripts/ build exactly this runtime from those sources, including the libfuse patch, so
it can be rebuilt with a changed libfuse and put in front of the same image (appimagetool's
--runtime-file). icepdf's own licences are in opt/icepdf-viewer/lib/legal, and those of the Java runtime
inside it in opt/icepdf-viewer/lib/runtime/legal.
