#include <arm_neon.h>
#include <cstdint>

void matvec_i8_dotprod(const int8_t *w, const float *ws, const int8_t *x, float xs,
                       const float *b, float *y, int rows, int cols) {
    for (int row = 0; row < rows; ++row, w += cols) {
        int32x4_t first = vdupq_n_s32(0);
        int32x4_t second = vdupq_n_s32(0);
        for (int col = 0; col < cols; col += 32) {
            first = vdotq_s32(first, vld1q_s8(w + col), vld1q_s8(x + col));
            second = vdotq_s32(second, vld1q_s8(w + col + 16), vld1q_s8(x + col + 16));
        }
        const int32_t sum = vaddvq_s32(vaddq_s32(first, second));
        y[row] = b[row] + ws[row] * xs * float(sum);
    }
}
