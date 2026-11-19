"""lz4.block over liblz4 through ctypes (see the package's docstring)."""
import ctypes, os

_lib = ctypes.CDLL(os.environ['MOUSE_LZ4'])
_c, _i = ctypes.c_char_p, ctypes.c_int
_lib.LZ4_compressBound.argtypes = [_i]; _lib.LZ4_compressBound.restype = _i
_lib.LZ4_compress_fast.argtypes = [_c, _c, _i, _i, _i]; _lib.LZ4_compress_fast.restype = _i
_lib.LZ4_compress_HC.argtypes = [_c, _c, _i, _i, _i]; _lib.LZ4_compress_HC.restype = _i
_lib.LZ4_decompress_safe.argtypes = [_c, _c, _i, _i]; _lib.LZ4_decompress_safe.restype = _i


class LZ4BlockError(Exception):
    pass


def compress(source, mode='default', store_size=True, acceleration=1, compression=9, return_bytearray=False):
    source = bytes(source)
    cap = _lib.LZ4_compressBound(len(source))
    dst = ctypes.create_string_buffer(cap)
    if mode == 'default':
        n = _lib.LZ4_compress_fast(source, dst, len(source), cap, 1)
    elif mode == 'fast':
        n = _lib.LZ4_compress_fast(source, dst, len(source), cap, acceleration)
    elif mode == 'high_compression':
        n = _lib.LZ4_compress_HC(source, dst, len(source), cap, compression)
    else:
        raise ValueError(f'unknown lz4 mode {mode!r}')
    if n <= 0:
        raise LZ4BlockError('compression failed')
    out = dst.raw[:n]
    if store_size:
        out = len(source).to_bytes(4, 'little') + out
    return bytearray(out) if return_bytearray else out


def decompress(source, uncompressed_size=-1, return_bytearray=False):
    source = bytes(source)
    if uncompressed_size < 0:
        uncompressed_size = int.from_bytes(source[:4], 'little'); source = source[4:]
    dst = ctypes.create_string_buffer(max(uncompressed_size, 1))
    n = _lib.LZ4_decompress_safe(source, dst, len(source), uncompressed_size)
    if n < 0:
        raise LZ4BlockError(f'decompression failed: corrupt input or insufficient space in destination buffer. Error code: {-n}')
    out = dst.raw[:n]
    return bytearray(out) if return_bytearray else out
