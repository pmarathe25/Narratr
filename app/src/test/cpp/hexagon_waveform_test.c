#include "waveform_rpc.h"

int narratr_waveform_skel_handle_invoke(uint64_t, uint32_t, waveform_rpc_arg *);

static _Alignas(8) int16_t input[WAVEFORM_WINDOWS * WAVEFORM_FRAMES];
static int32_t output[WAVEFORM_WINDOWS];
static uint32_t rng = 314159;

static int compare(void)
{
    waveform_rpc_arg open_args[3] = {0};
    if (narratr_waveform_skel_handle_invoke(0, WAVEFORM_RPC_OPEN, open_args) ||
        open_args[2].handle != 1) return 1;
    const uint64_t handle = open_args[2].handle;

    for (int trial = 0; trial < 128; ++trial) {
        int count = 1 + trial % WAVEFORM_WINDOWS;
        for (int window = 0; window < count; ++window) {
            for (int i = 0; i < WAVEFORM_FRAMES; ++i) {
                rng = rng * 1664525u + 1013904223u;
                input[window * WAVEFORM_FRAMES + i] =
                    trial % 4 == 0 ? 0 : (int16_t)(rng >> (trial % 4 + 10));
            }
        }
        input[(count - 1) * WAVEFORM_FRAMES + trial % WAVEFORM_FRAMES] = INT16_MIN;
        waveform_rpc_arg args[] = {
            {.buffer = {input, count * WAVEFORM_FRAMES * sizeof(*input)}},
            {.buffer = {output, count * sizeof(*output)}}
        };
        if (narratr_waveform_skel_handle_invoke(handle, WAVEFORM_RPC_PEAKS, args)) return 2;
        for (int window = 0; window < count; ++window) {
            int peak = 0;
            for (int i = 0; i < WAVEFORM_FRAMES; ++i) {
                int sample = input[window * WAVEFORM_FRAMES + i];
                int magnitude = sample < 0 ? -sample : sample;
                if (magnitude > peak) peak = magnitude;
            }
            if (output[window] != peak) return 3;
        }
        args[0].buffer.size--;
        if (!narratr_waveform_skel_handle_invoke(handle, WAVEFORM_RPC_PEAKS, args)) return 4;
        args[0].buffer.size++;
        args[0].buffer.data = input + 1;
        if (!narratr_waveform_skel_handle_invoke(handle, WAVEFORM_RPC_PEAKS, args)) return 5;
    }
    if (narratr_waveform_skel_handle_invoke(0, WAVEFORM_RPC_CLOSE, 0)) return 6;
    return 0;
}

// Linux exit syscall for the freestanding QEMU user-mode test.
void _start(void)
{
    register long status asm("r0") = compare();
    register long syscall asm("r6") = 93;
    asm volatile("trap0(#1)" : : "r"(status), "r"(syscall) : "memory");
    __builtin_unreachable();
}
