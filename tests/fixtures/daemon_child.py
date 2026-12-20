"""Report inherited descriptors before opening our own control channel."""

import json
import os
import socket
import stat


inherited = {}
for fd in map(int, os.listdir('/dev/fd')):
    if fd < 3:
        continue
    try:
        mode = os.fstat(fd).st_mode
    except OSError:
        continue  # The directory descriptor used by listdir has already closed.
    if stat.S_ISSOCK(mode):
        sock = socket.socket(fileno=fd)
        inherited[fd] = sock.getsockname()
        sock.detach()
    else:
        inherited[fd] = stat.filemode(mode)

with socket.socket(socket.AF_UNIX) as control:
    control.settimeout(20)
    control.connect('../child.sock')
    control.sendall(json.dumps(inherited).encode() + b'\n')
    while data := control.recv(1):
        control.sendall(data)
