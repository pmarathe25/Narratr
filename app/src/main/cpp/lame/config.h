#ifndef NARRATR_LAME_CONFIG_H
#define NARRATR_LAME_CONFIG_H

/* Portable encoder-only build of LAME 3.100. */
#define STDC_HEADERS 1
#define HAVE_ERRNO_H 1
#define HAVE_FCNTL_H 1
#define HAVE_INTTYPES_H 1
#define HAVE_STDINT_H 1
#define LAME_LIBRARY_BUILD 1
#define TAKEHIRO_IEEE754_HACK 1
#define USE_FAST_LOG 1
typedef float ieee754_float32_t;

#endif
