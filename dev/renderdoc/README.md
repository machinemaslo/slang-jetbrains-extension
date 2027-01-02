# RenderDoc capture and replay

See [software Vulkan replay](../validation.md#software-vulkan-replay),
[Windows replay](../validation.md#windows-replay) and the optional
[Vulkan submission observer](observer/README.md) for setup and checks.

## Capture data

Analysis version 18 records dispatch dimensions and reflected compute group
sizes. Older cached analyses are rebuilt from the original capture. Recorded
paths and digests participate in source verification. Remapping expires the
published capture instance. Multiple instances can share a digest.

The paged importer limits a frame to 1,000,000 distinct events, 8,000,000
accesses, 1,000,000 resources and 100,000 shader modules. The 512 MiB wire
budget, 8 MiB row limit, shader budget and 1,024-page limit apply independently.
The IDE holds decoded history in memory. The disk cache has a separate
128 MiB compressed budget. A frame that cannot be persisted can still be
used in memory.

The default summary retains up to 64 descriptors, eight constant blocks and
32 fields per block. The frame-wide constant budget is 4 MiB. On demand,
replay can return up to 1,024 descriptors per page and 32 blocks of up to
256 fields. Incomplete responses stay marked partial. When possible writers
exceed the limit, inspection shows a sample and suppresses source navigation.

## Replay isolation

RenderDoc 1.47 [resolves the Linux profile through `getpwuid`](https://github.com/baldurk/renderdoc/blob/v1.47/renderdoc/os/posix/linux/linux_stringio.cpp).
Changing `HOME` and the XDG variables alone left the desktop Vulkan cache in
use. An existing `vkshaders.cache` reproduced a crash in `libvulkan_intel.so`
when opening the extended playground capture. The same capture opened with
an empty profile and with a regenerated cache. The driver cause remains unknown.

The worker launcher checks that the native profile and its private directory
point to the same inode before starting RenderDoc. A session gets a private
copy of a compatible `vkshaders.cache`. A clean exit publishes it atomically.
The cache retains up to four snapshots of up to 16 MiB each. Missing driver
identity, ambiguous Vulkan adapters or disabled retention cause a cold start.
A crash evicts the snapshot. Eligible operations can retry once. Repeated
import crashes block that capture revision and installation until manual
retry, a revision or environment change, or a runtime reset.

Windows [resolves roaming application data through `SHGetKnownFolderPath`](https://github.com/baldurk/renderdoc/blob/v1.47/renderdoc/os/win32/win32_stringio.cpp).
Native Windows profile redirection remains open.

## Inspection

The project detail cache retains up to 256 results under a 48 MiB estimated
byte budget. Every lookup checks capture authorization and revision.
Measurements and shader replacements bypass this cache. Texture previews
use a separate store.

In **Inspect Bindings**, selecting a row does not request replay. Opening
it shows a focused preview. Structured reads align to whole records within
64 KiB pages. Filtering covers the selected record only. Before/after values
alone cannot establish that the application initialized the bytes.

The texture editor closes on remapping. Pixel history navigation targets the
verified pixel shader entry point. A modification cannot be attributed to a
specific source expression from pixel history alone.
