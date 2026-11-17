"""Compile IL2CPP output into libil2cpp.so with the Android NDK, on the PC.

The same compile tools/ondevice-il2cpp/build-il2cpp.sh in SilksongAndroid runs
on the phone, with the same flags: generated C++, the libil2cpp runtime,
bdwgc (amalgamated), zlib and brotli, linked against the player's baselib.a.
Objects are cached by a hash of source + flags, so after a patch only the
translation units that actually changed are rebuilt.

usage: build.py <cpp dir> <out .so> [--jobs N] [--opt -O2]
"""
import argparse, glob, hashlib, os, subprocess, sys, time
from concurrent.futures import ThreadPoolExecutor, as_completed

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
NDK = os.path.expandvars(r'%LOCALAPPDATA%\Android\Sdk\ndk\27.2.12479018')
LLVM = os.path.join(NDK, 'toolchains', 'llvm', 'prebuilt', 'windows-x86_64')
CLANG = os.path.join(LLVM, 'bin', 'clang.exe')
CLANGXX = os.path.join(LLVM, 'bin', 'clang++.exe')
SYSROOT = os.path.join(LLVM, 'sysroot')
UNITY = os.path.join(ROOT, '.cache', 'unity-6000.3.13f1')
IL2CPP = os.path.join(UNITY, 'editor', 'Editor', 'Data', 'il2cpp')
LIBIL2CPP = os.path.join(IL2CPP, 'libil2cpp')
EXTERNAL = os.path.join(IL2CPP, 'external')
BASELIB = os.path.join(UNITY, 'android', 'Variations', 'il2cpp', 'Release', 'StaticLibs', 'arm64-v8a', 'baselib.a')

TGT = ['--target=aarch64-linux-android33', '--sysroot=' + SYSROOT]
DEF = ['-DANDROID', '-DHAVE_INTTYPES_H', '-DNDEBUG', '-DTARGET_ARM64', '-DGC_NOT_DLL',
       '-DBASELIB_INLINE_NAMESPACE=il2cpp_baselib', '-DIL2CPP_MONO_DEBUGGER_DISABLED', '-DRUNTIME_IL2CPP',
       '-DIL2CPP_ENABLE_WRITE_BARRIERS=1', '-DIL2CPP_INCREMENTAL_TIME_SLICE=3',
       '-DIL2CPP_DEFAULT_DATA_DIR_PATH=Data', '-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__']
WARN = ['-Wno-invalid-offsetof', '-Wno-missing-declarations', '-Wno-unused-value', '-Wno-unknown-warning-option',
        '-Wno-pragma-once-outside-header', '-Wno-tautological-compare', '-Wno-null-conversion', '-Wno-undef-prefix',
        '-Wno-deprecated-declarations', '-Wno-format']
GCDEF = ['-DANDROID', '-DHAVE_INTTYPES_H', '-DNDEBUG', '-DGC_NOT_DLL', '-DHAVE_BOEHM_GC', '-DALL_INTERIOR_POINTERS=1',
         '-DGC_GCJ_SUPPORT=1', '-DJAVA_FINALIZATION=1', '-DNO_EXECUTE_PERMISSION=1', '-DGC_NO_THREADS_DISCOVERY=1',
         '-DIGNORE_DYNAMIC_LOADING=1', '-DGC_DONT_REGISTER_MAIN_STATIC_DATA=1', '-DGC_VERSION_MAJOR=7',
         '-DGC_VERSION_MINOR=7', '-DGC_VERSION_MICRO=0', '-DGC_THREADS=1', '-DUSE_MMAP=1', '-DUSE_MUNMAP=1',
         '-DIL2CPP_ENABLE_WRITE_BARRIERS=1', '-DIL2CPP_INCREMENTAL_TIME_SLICE=3', '-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__']


def cxxflags(opt):
    return ['-march=armv8-a', opt, '-fPIC', '-fexceptions', '-fno-rtti', '-funwind-tables', '-fvisibility=hidden',
            '-fomit-frame-pointer', '-fno-strict-overflow', '-ffunction-sections', '-fdata-sections',
            '-fstack-protector', '-no-canonical-prefixes'] + WARN


def inc(cpp):
    return ['-I' + cpp, '-I' + LIBIL2CPP, '-I' + os.path.join(LIBIL2CPP, 'pch'),
            '-I' + os.path.join(EXTERNAL, 'baselib', 'Include'),
            '-I' + os.path.join(EXTERNAL, 'baselib', 'Platforms', 'Android', 'Include'),
            '-I' + os.path.join(EXTERNAL, 'bdwgc', 'include'),
            '-I' + os.path.join(LIBIL2CPP, 'os', 'ClassLibraryPAL', 'brotli', 'include')]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('cpp'); ap.add_argument('out')
    ap.add_argument('--jobs', type=int, default=os.cpu_count())
    ap.add_argument('--opt', default='-O2')
    a = ap.parse_args()
    cpp = os.path.abspath(a.cpp)
    obj = os.path.join(os.path.dirname(os.path.abspath(a.out)), 'obj')
    os.makedirs(obj, exist_ok=True)
    err_log = os.path.join(obj, 'err.log')
    open(err_log, 'w').close()

    cxx = cxxflags(a.opt)
    units = []   # (source, object, argv)

    def unit(src, prefix, lang, std, flags):
        h = hashlib.sha1(open(src, 'rb').read())
        h.update(' '.join(flags).encode())
        o = os.path.join(obj, prefix + '_' + h.hexdigest()[:16] + '_' + os.path.basename(src) + '.o')
        units.append((src, o, [CLANG, '-x', lang, '-std=' + std] + flags + ['-c', src, '-o', o]))

    base = cxx + DEF + inc(cpp) + TGT
    for s in sorted(glob.glob(os.path.join(cpp, '*.cpp'))): unit(s, 'g', 'c++', 'c++17', base)
    for s in sorted(glob.glob(os.path.join(cpp, '*.c'))): unit(s, 'c', 'c', 'c11', base)
    for s in sorted(glob.glob(os.path.join(LIBIL2CPP, '**', '*.cpp'), recursive=True)): unit(s, 'r', 'c++', 'c++17', base)
    for s in sorted(glob.glob(os.path.join(LIBIL2CPP, '**', '*.c'), recursive=True)):
        if os.sep + 'brotli' + os.sep in s: continue
        unit(s, 'rc', 'c', 'c11', base)
    gc = ['-march=armv8-a', a.opt, '-fPIC', '-fvisibility=hidden', '-Wno-implicit-function-declaration'] + GCDEF + \
         ['-I' + os.path.join(EXTERNAL, 'bdwgc', 'include'), '-I' + os.path.join(EXTERNAL, 'bdwgc', 'libatomic_ops', 'src')] + TGT
    unit(os.path.join(EXTERNAL, 'bdwgc', 'extra', 'gc.c'), 'zgc', 'c', 'gnu99', gc)
    zl = ['-march=armv8-a', a.opt, '-fPIC', '-fvisibility=hidden', '-DZ_PREFIX', '-DHAVE_HIDDEN', '-DNDEBUG', '-DANDROID',
          '-I' + os.path.join(EXTERNAL, 'zlib')] + TGT
    for s in sorted(glob.glob(os.path.join(EXTERNAL, 'zlib', '*.c'))): unit(s, 'zl', 'c', 'gnu99', zl)
    br = os.path.join(LIBIL2CPP, 'os', 'ClassLibraryPAL', 'brotli')
    brf = ['-march=armv8-a', a.opt, '-fPIC', '-fvisibility=hidden', '-DNDEBUG', '-DANDROID',
           '-I' + os.path.join(br, 'include'), '-I' + LIBIL2CPP, '-I' + br] + TGT
    for s in sorted(glob.glob(os.path.join(br, '**', '*.c'), recursive=True)): unit(s, 'br', 'c', 'gnu99', brf)

    todo = [u for u in units if not os.path.exists(u[1])]
    # biggest first: the long poles start early
    todo.sort(key=lambda u: -os.path.getsize(u[0]))
    print(f'{len(units)} translation units, {len(todo)} to compile, {a.jobs} jobs', flush=True)
    t0 = time.time(); failed = []

    def run(u):
        r = subprocess.run(u[2], capture_output=True, text=True)
        return u, r

    done = 0
    with ThreadPoolExecutor(a.jobs) as ex:
        for f in as_completed([ex.submit(run, u) for u in todo]):
            u, r = f.result(); done += 1
            if r.returncode or not os.path.exists(u[1]):
                failed.append(u[0])
                with open(err_log, 'a', encoding='utf-8') as e: e.write(f'### {u[0]}\n{r.stderr}\n')
            if done % 100 == 0:
                print(f'  {done}/{len(todo)}  {time.time() - t0:.0f}s', flush=True)
    print(f'compiled in {time.time() - t0:.0f}s, {len(failed)} failed', flush=True)
    if failed:
        print('first failures:', failed[:5]); print(open(err_log, encoding='utf-8').read()[:3000])
        sys.exit(1)

    objs = [u[1] for u in units]
    rsp = os.path.join(obj, 'link.rsp')
    with open(rsp, 'w') as f:
        f.write('\n'.join('"' + o.replace('\\', '/') + '"' for o in objs + [BASELIB]))
    link = [CLANGXX] + TGT + ['-shared', '-fPIC', '-fuse-ld=lld', '-Wl,-soname,libil2cpp.so', '-Wl,-z,max-page-size=16384',
                              '-Wl,--gc-sections', '-static-libstdc++', '-o', os.path.abspath(a.out), '@' + rsp,
                              '-llog', '-lm', '-ldl', '-lc', '-Wl,--no-undefined']
    t1 = time.time()
    r = subprocess.run(link, capture_output=True, text=True)
    if r.returncode:
        print('link failed:\n' + r.stderr[:4000]); sys.exit(1)
    print(f'linked {a.out} ({os.path.getsize(a.out) // 1024 // 1024} MB) in {time.time() - t1:.0f}s')


main()
