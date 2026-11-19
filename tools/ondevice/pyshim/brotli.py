"""Stand-in for brotli on the phone: UnityPy imports it, MOUSE's files never use it."""


class error(Exception):
    pass


def decompress(data):
    raise error('brotli is not available on the phone')


def compress(data, *a, **k):
    raise error('brotli is not available on the phone')
