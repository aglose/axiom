#!/usr/bin/env python3
"""process-cpu.py <pid>: CPU milliseconds of a process and of its children that have ended.

For a Gradle daemon that is Gradle and every test JVM of its builds. macOS and Linux."""
import ctypes, os, sys

pid = int(sys.argv[1])
if sys.platform == "darwin":
    # struct rusage_info_v1 as 64-bit words: 2 and 3 are the process's own user and system time, 12 and 13
    # those of its ended children, in Mach time units
    fields = (ctypes.c_uint64 * 32)()
    timebase = (ctypes.c_uint32 * 2)()
    libc = ctypes.CDLL(None)
    libc.mach_timebase_info(timebase)
    if libc.proc_pid_rusage(pid, 1, ctypes.byref(fields)) != 0:
        sys.exit(f"No process {pid}")
    print(round((fields[2] + fields[3] + fields[12] + fields[13]) * timebase[0] / timebase[1] / 1e6))
else:
    with open(f"/proc/{pid}/stat") as f:
        times = f.read().rpartition(")")[2].split()[11:15]  # utime stime cutime cstime
    print(round(sum(map(int, times)) * 1000 / os.sysconf("SC_CLK_TCK")))
