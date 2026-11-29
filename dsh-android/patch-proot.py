#!/usr/bin/env python3
import sys, shutil, os

def patch(path, replacements):
    data = bytearray(open(path, 'rb').read())
    for old, new in replacements:
        old_b = old.encode()
        new_b = new.encode() + b'\x00'
        idx = data.find(old_b)
        if idx < 0:
            print(f"  !! not found: {old}")
            continue
        # only replace the first occurrence, keep string NUL-terminated
        data[idx:idx+len(new_b)] = new_b
        print(f"  patched '{old}' -> '{new}' @0x{idx:x}")
    open(path, 'wb').write(data)

def main():
    src_proot = sys.argv[1]
    src_talloc = sys.argv[2]
    src_shmem = sys.argv[3]
    src_loader = sys.argv[4]
    outdir = sys.argv[5]
    os.makedirs(outdir, exist_ok=True)

    proot = os.path.join(outdir, 'libproot.so')
    shutil.copyfile(src_proot, proot)
    print("proot:")
    patch(proot, [
        ('/data/data/com.termux/files/usr/lib', '$ORIGIN'),
        ('libtalloc.so.2', 'libtalloc.so'),
    ])
    os.chmod(proot, 0o755)

    talloc = os.path.join(outdir, 'libtalloc.so')
    shutil.copyfile(src_talloc, talloc)
    os.chmod(talloc, 0o755)

    shmem = os.path.join(outdir, 'libandroid-shmem.so')
    shutil.copyfile(src_shmem, shmem)
    os.chmod(shmem, 0o755)

    loader = os.path.join(outdir, 'libproot_loader.so')
    shutil.copyfile(src_loader, loader)
    os.chmod(loader, 0o755)
    print("done ->", outdir)

if __name__ == '__main__':
    main()
