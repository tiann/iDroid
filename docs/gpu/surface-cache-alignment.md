# Cached IOSurface row alignment

`gpu-host` supports surface blocks in shared surface RAM only with a device cache. Its
`surface_block` rejects uncached requests and its surface and holder tables are dynamic.
The guest's feature word must describe this contract with `SURFACE_CACHE_EVERY`.

The generic reims-vgpu library offers that bit only with its Shared pool. iDroid's host
does not use that pool: it allocates surface RAM itself and implements the block lifecycle
over its own socket protocol. The bit does not require a new device operation, shader
feature, or Vulkan extension. The host adds it to the bundle's feature answer only when
surface RAM, `SURFACE_PAGES`, and `SURFACE_CACHE` are available. The library's negotiated
device features and the alignment of ordinary linear textures remain unchanged.

Without the bit, `RgfxIOSurface.mm::placeInPlace` checks rows against the device's linear
texture alignment. On the tested device this is 256 bytes. A 1170-pixel tile can have
4736-byte rows, aligned to 64 but not 256 bytes. It then falls back to a copy block. The
host does not implement the three-scalar shared-copy selector, so each process gets its
own copy. A compositor can import empty pixels before the producer's GPU write-back and
retain the empty tile. Those private blocks are absent from the host's surface-writer
tracking. Waiting only for already registered writers cannot fix this case.

With the cache contract, the bundle checks the copy alignment, 16 bytes, and imports the
same tile through a shared cached surface block. Diagnostic traces on MEIZU 21 Pro showed
the 1170-by-1536 tiles entering the shared path, with their writers registered before the
compositor imports them. The earlier trace had private-copy fallbacks at these imports.

## Updates after import

The cache contract alone is insufficient: a live Baidu page still developed a black body
after the initial page and cold-restore checks passed. `TEXTURE_FROM_IOSURFACE` is not sent
again for every write to an existing texture, so waiting there covers only import time.

The host must also negotiate `SURFACE_ORDER` and `COMMIT_ORDER`, masked by the device's
actual offer. The bundle already emits the corresponding command-stream operations,
and the runtime already implements the waits. These features need no extra kext selector.
The first orders reads and writes of shared surfaces across queues/processes; the second
preserves a process's cross-queue commit order. On the tested runtime the accepted mask
changes from `0x4000000` to `0x4040800`. Neither increases the import timeout nor changes
the Vulkan feature policy.

## Reproduction and regression check

Serve `gpu/tests/fixtures/surface-cache.html` locally and open it in guest Safari through
an ADB reverse port. This page uses local CSS, SVG, text, and multiply blending; it needs
no external images or services. The optional `/report` POST records DOM readiness and
scroll position when the test server supports it.

1. Keep the page at its top and force-stop/restart the Android Dev app. Reopen Safari
   without reloading the restored tab. Check only after the page has reported `pageshow`.
2. Repeat with independent GPU cache directories using the host's `--env HOME=...` option,
   then repeat with the ordinary cache and no diagnostic host options.
3. The green header, blue circle, yellow square, SVG star, overlapping colored rectangles,
   and alternating row backgrounds must all appear. No solid black strip is expected.
   The circle must have equal horizontal and vertical diameters.
4. Scroll through the rows and return to the top. Background/resume the Android app and
   check that the same content, geometry, and touch positions survive.
5. On a live page, repeat scroll, return-to-top, and reload, then leave it running. Retain
   captures during updates as well as after they settle; static-page checks alone did not
   expose the later black body.

An uncompleted page load is a separate failure; neither a reload nor a delayed successful
capture changes an earlier failing capture into a pass. Retain the images and logs for
each cycle. `TU_DEBUG=sysmem` and copying every surface did not reliably fix the original
reproduction and are not part of the fix.
