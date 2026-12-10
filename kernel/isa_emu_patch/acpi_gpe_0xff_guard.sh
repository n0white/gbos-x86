#!/bin/sh
# Surface Laptop 7 (Intel Lunar Lake): guard ACPICA SCI dispatch against transient
# all-ones (0xFFFF / 0xFF) ACPI PM1 / GPE I/O port reads during s2idle resume, and
# prevent acpi_ev_detect_gpe() from dispatching software-masked GPEs (mask_for_run).
# Idempotent.
set -e
SRC=${SRC:-/build/src}

python3 - "$SRC" << 'PY'
import os, sys

src = sys.argv[1]

# 1. drivers/acpi/acpica/evevent.c: guard acpi_ev_fixed_event_detect()
ev_path = os.path.join(src, "drivers/acpi/acpica/evevent.c")
with open(ev_path, "r", encoding="utf-8") as f:
    ev = f.read()

marker_ev = "Guard against floating all-ones ACPI PM1 I/O reads"
if marker_ev not in ev:
    target_ev = """\tstatus = acpi_hw_register_read(ACPI_REGISTER_PM1_STATUS, &fixed_status);
\tstatus |=
\t    acpi_hw_register_read(ACPI_REGISTER_PM1_ENABLE, &fixed_enable);
\tif (ACPI_FAILURE(status)) {
\t\treturn (int_status);
\t}"""
    repl_ev = target_ev + """

\t/* Guard against floating all-ones ACPI PM1 I/O reads during s2idle resume */
\tif ((fixed_status & 0xFFFF) == 0xFFFF && (fixed_enable & 0xFFFF) == 0xFFFF) {
\t\treturn (int_status);
\t}"""
    assert target_ev in ev, f"target not found in {ev_path}"
    ev = ev.replace(target_ev, repl_ev, 1)
    with open(ev_path, "w", encoding="utf-8") as f:
        f.write(ev)

# 2. drivers/acpi/acpica/evgpe.c: guard acpi_ev_detect_gpe()
gpe_path = os.path.join(src, "drivers/acpi/acpica/evgpe.c")
with open(gpe_path, "r", encoding="utf-8") as f:
    gp = f.read()

marker_gpe = "Guard against floating all-ones ACPI GPE I/O reads"
if marker_gpe not in gp:
    target_gpe = """\tenabled_status_byte = (u8)(status_reg & enable_reg);"""
    repl_gpe = """\t/* Guard against floating all-ones ACPI GPE I/O reads during s2idle resume */
\tif ((status_reg & 0xFF) == 0xFF && (enable_reg & 0xFF) == 0xFF) {
\t\tgoto error_exit;
\t}

\t/* Never dispatch a software-masked GPE */
\tif (register_bit & gpe_register_info->mask_for_run) {
\t\tgoto error_exit;
\t}

\tenabled_status_byte = (u8)(status_reg & enable_reg);"""
    assert target_gpe in gp, f"target not found in {gpe_path}"
    gp = gp.replace(target_gpe, repl_gpe, 1)
    with open(gpe_path, "w", encoding="utf-8") as f:
        f.write(gp)

print("acpi_gpe_0xff_guard: OK")
PY

grep -q "Guard against floating all-ones ACPI PM1 I/O reads" "$SRC/drivers/acpi/acpica/evevent.c"
grep -q "Guard against floating all-ones ACPI GPE I/O reads" "$SRC/drivers/acpi/acpica/evgpe.c"
grep -q "Never dispatch a software-masked GPE" "$SRC/drivers/acpi/acpica/evgpe.c"
