# Third-party headers (fork)

Headers only, used to compile `iosApp/iosApp/Player/NuvioPlacebo.c` (seek-bar pictures through libplacebo).
The libraries themselves come from MPVKit (Libplacebo 7.360.1, MoltenVK 1.4.1), which the app already links.

- `include/libplacebo/`: libplacebo 7.360.1 public headers, copied from MPVKit's `Libplacebo.xcframework`
  (Windows-only and FFmpeg/dav1d helper headers left out). LGPL-2.1, see `licenses/libplacebo-LGPL-2.1.txt`.
  Must match the Libplacebo version MPVKit links (check `PL_API_VER` in `include/libplacebo/config.h`).
- `include/vulkan/`, `include/vk_video/`: Khronos Vulkan-Headers v1.4.328 (the C headers libplacebo's
  `vulkan.h` needs). Apache-2.0 OR MIT, see `licenses/`.
