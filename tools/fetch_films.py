#!/usr/bin/env python3
"""Real shaky films for the bench: a few from the SIGGRAPH 2013 set (Liu et al.), taken out of its large ZIP files, and one more."""
import io, re, sys, time, urllib.request, zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

OUT = Path(sys.argv[1]); OUT.mkdir(exist_ok=True)

class Remote(io.RawIOBase):
    """A file on a server, read in pieces."""
    def __init__(self, url):
        self.url, self.at = url, 0
        with urllib.request.urlopen(urllib.request.Request(url, method="HEAD"), timeout=60) as r: self.size = int(r.headers["Content-Length"])
    def seekable(self): return True
    def readable(self): return True
    def tell(self): return self.at
    def seek(self, to, whence=0): self.at = to + (0, self.at, self.size)[whence]; return self.at
    def readinto(self, b):
        if self.at >= self.size or not len(b): return 0
        for attempt in range(6):
            try:
                with urllib.request.urlopen(urllib.request.Request(self.url, headers={"Range": f"bytes={self.at}-{min(self.size, self.at + len(b)) - 1}"}), timeout=120) as r: data = r.read()
                break
            except OSError:
                if attempt == 5: raise
                time.sleep(3)
        b[:len(data)] = data; self.at += len(data); return len(data)

def some(kind, count):
    z = zipfile.ZipFile(io.BufferedReader(Remote(f"http://liushuaicheng.org/SIGGRAPH2013/data/{kind}.zip"), 1 << 20))
    films = sorted((i for i in z.infolist() if re.search(r"\.(avi|mp4|mov)$", i.filename, re.I) and "__MACOSX" not in i.filename and not re.search(r"stb|stab|result", i.filename, re.I) and i.file_size > 2e6), key=lambda i: i.file_size)
    for i in films[1:1 + count]:
        to = OUT / (kind + "-" + re.sub(r"[^\w.]", "_", i.filename.rsplit("/", 1)[-1])); to.write_bytes(z.read(i)); print(to, i.file_size, flush=True)

with ThreadPoolExecutor(4) as pool:
    jobs = [pool.submit(some, *x) for x in (("Regular", 2), ("Running", 2), ("QuickRotation", 1), ("Parallax", 1))]
    urllib.request.urlretrieve("https://s3.amazonaws.com/python-vidstab/ostrich.mp4", OUT / "ostrich.mp4")
    for j in jobs: j.result()
