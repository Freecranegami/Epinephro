# ZeroFG frame generation (ZeroFGLabs/ZeroFG, Apache-2.0): a third engine next to Lossless Scaling and Win-FG, with the same
# C interface. engine/ holds its sources and compiled shaders, unchanged.
add_library(zerofgcore SHARED bridge.cpp engine/src/zerofg.cc engine/src/df/df_context.cc engine/src/hud/hud_layer.cc)
set_target_properties(zerofgcore PROPERTIES CXX_STANDARD 20 CXX_STANDARD_REQUIRED ON CXX_VISIBILITY_PRESET hidden)
target_include_directories(zerofgcore PRIVATE engine/include engine/src engine/shaders/prebuilt/rc3)
target_link_libraries(zerofgcore PRIVATE log)
# ZeroFG takes every Vulkan function from the loader it is given: nothing here may bind to libvulkan.
target_compile_definitions(zerofgcore PRIVATE VK_NO_PROTOTYPES=1)
