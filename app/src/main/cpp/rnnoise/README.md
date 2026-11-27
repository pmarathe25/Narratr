The archive contains the BSD-licensed Xiph RNNoise inference sources and standard model
from [werman/noise-suppression-for-voice, revision 0b8c03b](https://github.com/werman/noise-suppression-for-voice/tree/0b8c03b368ca609247a0cb65b0c8eb651759dd69/external/rnnoise).
It includes the inference C files listed in CMakeLists.txt, their headers, COPYING and model_version.
The only source change is omission of the `#ifndef DISABLE_DEBUG_FLOAT` blocks in
`rnnoise_data.c`, which duplicate quantized weights for upstream debugging.
CMake extracts the archive locally for each ABI.
