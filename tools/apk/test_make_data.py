"""data.apk must open in Android's java.util.zip.ZipFile, not only in Python's.

usage: python test_make_data.py

MouseActivity.stageIl2cppData reads assets/bin/Data/unity_app_guid out of data.apk with
java.util.zip.ZipFile. On Android that is OpenJDK 8's native zip_util.c, which looks at the
zip64 end record only when the 32-bit end record says so with a 0xFFFFFFFF / 0xFFFF field.
Python writes the zip64 end record as soon as the central directory starts past 2 GiB but
keeps the real values in the 32-bit record, which fit below 4 GiB: zip_util.c then places the
central directory 76 bytes too far (the size of the zip64 end record and its locator) and
fails with "invalid CEN header (bad signature)". The phone built code then runs with the
metadata of the previous build and crashes at start.
"""
import io, os, struct, sys, tempfile, zipfile

HERE = os.path.dirname(os.path.abspath(__file__)); sys.path.insert(0, HERE)
import make_data


def jdk8_read_cen(data):
    """readCEN of zip_util.c (OpenJDK 8, Android's ZipFile): where it finds the central
    directory, then every one of its entries, each checked for its signature."""
    endpos = data.rfind(b'PK\x05\x06')
    total, cenlen, cenoff = struct.unpack_from('<HII', data, endpos + 10)
    if cenlen == 0xFFFFFFFF or cenoff == 0xFFFFFFFF or total == 0xFFFF:
        locator = endpos - 20
        assert data[locator:locator + 4] == b'PK\x06\x07', 'no zip64 locator'
        end64pos, = struct.unpack_from('<Q', data, locator + 8)
        assert data[end64pos:end64pos + 4] == b'PK\x06\x06', 'no zip64 end record'
        total, cenlen = struct.unpack_from('<QQ', data, end64pos + 32)
        endpos = end64pos
    pos = endpos - cenlen
    for i in range(total):
        assert data[pos:pos + 4] == b'PK\x01\x02', f'invalid CEN header (bad signature): entry {i} at {pos}'
        name, extra, comment = struct.unpack_from('<HHH', data, pos + 28)
        pos += 46 + name + extra + comment
    return endpos - cenlen


def zip64_apk():
    """A small archive in the shape of data.apk: Python writes its zip64 end record once the
    central directory starts past ZIP64_LIMIT, here lowered from 2 GiB to a few bytes."""
    with tempfile.TemporaryDirectory() as tmp:
        path = os.path.join(tmp, 'data.apk')
        limit = zipfile.ZIP64_LIMIT
        zipfile.ZIP64_LIMIT = 64
        try:
            with zipfile.ZipFile(path, 'w', zipfile.ZIP_STORED, allowZip64=True) as z:
                z.writestr('assets/bin/Data/unity_app_guid', b'2c45cbac-0ca4-d2b5-d898-f443ee166f0d')
                z.writestr('assets/bin/Data/data.unity3d', b'\0' * 256)
        finally:
            zipfile.ZIP64_LIMIT = limit
        make_data.drop_zip64_end(path)
        return open(path, 'rb').read()


def test_android_zipfile_finds_the_central_directory():
    jdk8_read_cen(zip64_apk())


def test_unity_reader_sees_no_zip64_markers():
    # Unity's reader refuses a 32-bit end record holding 0xFFFFFFFF (tried on the phone).
    data = zip64_apk()
    total, cenlen, cenoff = struct.unpack_from('<HII', data, data.rfind(b'PK\x05\x06') + 10)
    assert 0xFFFF not in (total,) and 0xFFFFFFFF not in (cenlen, cenoff)


def test_still_a_valid_zip():
    with zipfile.ZipFile(io.BytesIO(zip64_apk())) as z:
        assert z.read('assets/bin/Data/unity_app_guid') == b'2c45cbac-0ca4-d2b5-d898-f443ee166f0d'
        assert z.testzip() is None


def test_zip32_left_alone():
    with tempfile.TemporaryDirectory() as tmp:
        path = os.path.join(tmp, 'small.apk')
        with zipfile.ZipFile(path, 'w', zipfile.ZIP_STORED) as z:
            z.writestr('a', b'a')
        before = open(path, 'rb').read()
        make_data.drop_zip64_end(path)
        assert open(path, 'rb').read() == before


if __name__ == '__main__':
    failed = 0
    for name, test in sorted(globals().items()):
        if name.startswith('test_'):
            try:
                test(); print('ok  ', name)
            except Exception as e:
                failed += 1; print('FAIL', name, '--', type(e).__name__, e)
    sys.exit(1 if failed else 0)
