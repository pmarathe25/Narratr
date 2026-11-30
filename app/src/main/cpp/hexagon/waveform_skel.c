#include "waveform_rpc.h"
#include <hexagon_protos.h>

static int32_t window_peak(const int16_t *samples)
{
    samples = __builtin_assume_aligned(samples, 8);
    uint64_t maximum = 0;
    for (int i = 0; i < WAVEFORM_FRAMES; i += 4) {
        uint64_t packed;
        __builtin_memcpy(&packed, samples + i, sizeof(packed));
        // The unsaturated absolute value represents -32768 as unsigned 0x8000.
        maximum = Q6_P_vmaxuh_PP(maximum, Q6_P_vabsh_P(packed));
    }

    int32_t peak = 0;
    for (int lane = 0; lane < 4; ++lane) {
        int32_t magnitude = (uint16_t)(maximum >> (lane * 16));
        if (magnitude > peak) peak = magnitude;
    }
    return peak;
}

// FastRPC calls open/close around the module's stateless peak operation.
__attribute__((visibility("default")))
int narratr_waveform_skel_handle_invoke(uint64_t handle, uint32_t call, waveform_rpc_arg *args)
{
    if (call == WAVEFORM_RPC_OPEN && args) {
        args[2].handle = 1;
        return 0;
    }
    if (call == WAVEFORM_RPC_CLOSE) return 0;
    if (call != WAVEFORM_RPC_PEAKS || handle != 1 || !args) return -1;

    const int16_t *samples = args[0].buffer.data;
    int32_t *peaks = args[1].buffer.data;
    size_t output_bytes = args[1].buffer.size;
    size_t windows = output_bytes / sizeof(*peaks);
    if (!samples || !peaks || ((uintptr_t)samples & 7) || ((uintptr_t)peaks & 3) ||
        windows == 0 || windows > WAVEFORM_WINDOWS ||
        output_bytes != windows * sizeof(*peaks) ||
        args[0].buffer.size != windows * WAVEFORM_FRAMES * sizeof(*samples)) return -1;

    for (size_t window = 0; window < windows; ++window) {
        peaks[window] = window_peak(samples + window * WAVEFORM_FRAMES);
    }
    return 0;
}
