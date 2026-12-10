#!/bin/sh
# Surface Laptop 7 (Intel Lunar Lake): eliminate the 3.06s ssam_serial_hub_pm_resume()
# delay caused by UART wakeup RX glitch dropping the first D0-entry request and hitting
# the 3000ms SSH_RTL_REQUEST_TIMEOUT.
# Idempotent.
set -e
SRC=${SRC:-/build/src}

python3 - "$SRC" << 'PY'
import os, sys

src = sys.argv[1]

# 1. core.c: add <linux/delay.h> if missing and brief 20ms settle before D0-entry on resume
core_p = os.path.join(src, "drivers/platform/surface/aggregator/core.c")
with open(core_p, "r", encoding="utf-8") as f:
    core = f.read()

if "#include <linux/delay.h>" not in core:
    core = core.replace("#include <linux/device.h>\n", "#include <linux/delay.h>\n#include <linux/device.h>\n", 1)

marker = "Settle UART RX after s2idle wakeup before D0-entry"
if marker not in core:
    target = """\tssam_irq_disarm_wakeup(c);

\tstatus = ssam_ctrl_notif_d0_entry(c);"""
    repl = """\tssam_irq_disarm_wakeup(c);

\t/* Settle UART RX after s2idle wakeup before D0-entry */
\tmsleep(20);

\tstatus = ssam_ctrl_notif_d0_entry(c);"""
    assert target in core, "target not found in core.c"
    core = core.replace(target, repl, 1)

with open(core_p, "w", encoding="utf-8") as f:
    f.write(core)

# 2. ssh_request_layer.c: reduce SSH_RTL_REQUEST_TIMEOUT 3000ms -> 600ms
rtl_p = os.path.join(src, "drivers/platform/surface/aggregator/ssh_request_layer.c")
with open(rtl_p, "r", encoding="utf-8") as f:
    rtl = f.read()
if "ms_to_ktime(3000)" in rtl:
    rtl = rtl.replace("#define SSH_RTL_REQUEST_TIMEOUT\t\t\tms_to_ktime(3000)",
                      "#define SSH_RTL_REQUEST_TIMEOUT\t\t\tms_to_ktime(600)", 1)
    with open(rtl_p, "w", encoding="utf-8") as f:
        f.write(rtl)

# 3. ssh_packet_layer.c: reduce SSH_PTL_PACKET_TIMEOUT 1000ms -> 250ms
ptl_p = os.path.join(src, "drivers/platform/surface/aggregator/ssh_packet_layer.c")
with open(ptl_p, "r", encoding="utf-8") as f:
    ptl = f.read()
if "ms_to_ktime(1000)" in ptl:
    ptl = ptl.replace("#define SSH_PTL_PACKET_TIMEOUT\t\t\tms_to_ktime(1000)",
                      "#define SSH_PTL_PACKET_TIMEOUT\t\t\tms_to_ktime(250)", 1)
    with open(ptl_p, "w", encoding="utf-8") as f:
        f.write(ptl)

print("surface_ssam_fast_resume: OK")
PY

grep -q "Settle UART RX after s2idle wakeup" "$SRC/drivers/platform/surface/aggregator/core.c"
grep -q "ms_to_ktime(600)" "$SRC/drivers/platform/surface/aggregator/ssh_request_layer.c"
grep -q "ms_to_ktime(250)" "$SRC/drivers/platform/surface/aggregator/ssh_packet_layer.c"
