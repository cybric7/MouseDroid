"""Stand-in for python-lz4 on the phone, where there is no compiled lz4 module.

Only what the data tools and UnityPy call: lz4.block.compress / decompress.
The work is done by liblz4 itself (libmouselz4.so in the APK, built from LZ4 1.9.4
by tools/shader-port/native/build_android.sh; the path comes in MOUSE_LZ4), so
the bytes are the ones the PC's python-lz4 writes.
"""
from . import block  # noqa: F401
