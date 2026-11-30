#ifndef NARRATR_WAVEFORM_RPC_H
#define NARRATR_WAVEFORM_RPC_H

#include <stddef.h>
#include <stdint.h>

#define WAVEFORM_FRAMES 384
#define WAVEFORM_WINDOWS 64

// The public FastRPC remote_arg ABI has pointer-sized buffers and 64-bit handles.
// https://github.com/qualcomm/fastrpc/blob/development/inc/remote.h
typedef union {
    struct {
        void *data;
        size_t size;
    } buffer;
    uint64_t handle;
} waveform_rpc_arg;

#define WAVEFORM_RPC_OPEN  ((2u << 16) | 1u)
#define WAVEFORM_RPC_CLOSE ((1u << 24) | (1u << 4))
#define WAVEFORM_RPC_PEAKS ((2u << 24) | (1u << 16) | (1u << 8))

#endif
