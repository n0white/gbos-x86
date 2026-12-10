#!/bin/sh
# Fix btintel_pcie D3 suspend timeout (-EBUSY) blocking s2idle on Intel Lunar Lake (BE201 / Surface Laptop 7):
# 1. Refresh BTINTEL_PCIE_CSR_BOOT_STAGE_REG directly instead of relying solely on cached state.
# 2. Skip sleep-control write & wait if already in D3 or controller is in error/halted state.
# 3. On GP0 timeout during D3 entry, check hardware D3 state and return 0 instead of -EBUSY so Bluetooth
#    firmware error state never aborts system-wide s2idle.
# 4. On resume, skip waiting if controller is halted/in error, and allow D0 timeout recovery if already in D0.
# Idempotent.
set -e
SRC=${SRC:-/build/src}

python3 - "$SRC" << 'PY'
import os, sys

src = sys.argv[1]
p = os.path.join(src, "drivers/bluetooth/btintel_pcie.c")
with open(p, "r", encoding="utf-8") as f:
    text = f.read()

marker = "allowing suspend"
if marker not in text:
    old_suspend = """\tdata->pm_sx_event = mesg.event;

\tdata->gp0_received = false;

\tstart = ktime_get();

\t/* Refer: 6.4.11.7 -> Platform power management */
\tbtintel_pcie_wr_sleep_cntrl(data, dxstate);
\terr = wait_event_timeout(data->gp0_wait_q, data->gp0_received,
\t\t\t\t msecs_to_jiffies(BTINTEL_DEFAULT_INTR_TIMEOUT_MS));
\tif (err == 0) {
\t\tbt_dev_err(data->hdev,
\t\t\t   "Timeout (%u ms) on alive interrupt for D3 entry",
\t\t\t   BTINTEL_DEFAULT_INTR_TIMEOUT_MS);
\t\treturn -EBUSY;
\t}"""

    new_suspend = """\tdata->pm_sx_event = mesg.event;

\tdata->boot_stage_cache = btintel_pcie_rd_reg32(data,
\t\t\tBTINTEL_PCIE_CSR_BOOT_STAGE_REG);
\tif (btintel_pcie_in_d3(data)) {
\t\tdata->alive_intr_ctxt = BTINTEL_PCIE_D3;
\t\treturn 0;
\t}
\tif (btintel_pcie_in_error(data) || btintel_pcie_in_device_halt(data) ||
\t    test_bit(BTINTEL_PCIE_CORE_HALTED, &data->flags)) {
\t\tbt_dev_warn(data->hdev,
\t\t\t    "Controller in error/halted state before D3 entry (boot_stage=0x%08x), allowing suspend",
\t\t\t    data->boot_stage_cache);
\t\treturn 0;
\t}

\tdata->gp0_received = false;

\tstart = ktime_get();

\t/* Refer: 6.4.11.7 -> Platform power management */
\tbtintel_pcie_wr_sleep_cntrl(data, dxstate);
\terr = wait_event_timeout(data->gp0_wait_q, data->gp0_received,
\t\t\t\t msecs_to_jiffies(BTINTEL_DEFAULT_INTR_TIMEOUT_MS));
\tif (err == 0) {
\t\tdata->boot_stage_cache = btintel_pcie_rd_reg32(data,
\t\t\t\tBTINTEL_PCIE_CSR_BOOT_STAGE_REG);
\t\tif (btintel_pcie_in_d3(data)) {
\t\t\tbt_dev_warn(data->hdev,
\t\t\t\t    "Missed alive interrupt for D3 entry, controller already in D3");
\t\t\tdata->alive_intr_ctxt = BTINTEL_PCIE_D3;
\t\t\treturn 0;
\t\t}
\t\tbt_dev_warn(data->hdev,
\t\t\t    "Timeout (%u ms) on alive interrupt for D3 entry (boot_stage=0x%08x), allowing suspend",
\t\t\t    BTINTEL_DEFAULT_INTR_TIMEOUT_MS,
\t\t\t    data->boot_stage_cache);
\t\treturn 0;
\t}"""

    assert old_suspend in text, "old_suspend not found in btintel_pcie.c"
    text = text.replace(old_suspend, new_suspend, 1)

    old_resume = """\tif (data->pm_sx_event == PM_EVENT_FREEZE ||
\t    data->pm_sx_event == PM_EVENT_HIBERNATE) {
\t\tset_bit(BTINTEL_PCIE_CORE_HALTED, &data->flags);
\t\tbtintel_pcie_reset(data->hdev);
\t\treturn 0;
\t}

\t/* Refer: 6.4.11.7 -> Platform power management */
\tbtintel_pcie_wr_sleep_cntrl(data, BTINTEL_PCIE_STATE_D0);
\terr = wait_event_timeout(data->gp0_wait_q, data->gp0_received,
\t\t\t\t msecs_to_jiffies(BTINTEL_DEFAULT_INTR_TIMEOUT_MS));
\tif (err == 0) {
\t\tbt_dev_err(data->hdev,
\t\t\t   "Timeout (%u ms) on alive interrupt for D0 entry",
\t\t\t   BTINTEL_DEFAULT_INTR_TIMEOUT_MS);

\t\t/* Trigger function level reset if the controller is in error
\t\t * state during resume() to bring back the controller to
\t\t * operational mode
\t\t */

\t\tdata->boot_stage_cache = btintel_pcie_rd_reg32(data,
\t\t\t\tBTINTEL_PCIE_CSR_BOOT_STAGE_REG);"""

    new_resume = """\tif (data->pm_sx_event == PM_EVENT_FREEZE ||
\t    data->pm_sx_event == PM_EVENT_HIBERNATE) {
\t\tset_bit(BTINTEL_PCIE_CORE_HALTED, &data->flags);
\t\tbtintel_pcie_reset(data->hdev);
\t\treturn 0;
\t}

\tdata->boot_stage_cache = btintel_pcie_rd_reg32(data,
\t\t\tBTINTEL_PCIE_CSR_BOOT_STAGE_REG);
\tif (btintel_pcie_in_error(data) || btintel_pcie_in_device_halt(data) ||
\t    test_bit(BTINTEL_PCIE_CORE_HALTED, &data->flags)) {
\t\tbt_dev_warn(data->hdev,
\t\t\t    "Controller in error/halted state on D0 entry (boot_stage=0x%08x), skipping wait",
\t\t\t    data->boot_stage_cache);
\t\treturn 0;
\t}

\t/* Refer: 6.4.11.7 -> Platform power management */
\tbtintel_pcie_wr_sleep_cntrl(data, BTINTEL_PCIE_STATE_D0);
\terr = wait_event_timeout(data->gp0_wait_q, data->gp0_received,
\t\t\t\t msecs_to_jiffies(BTINTEL_DEFAULT_INTR_TIMEOUT_MS));
\tif (err == 0) {
\t\tbt_dev_err(data->hdev,
\t\t\t   "Timeout (%u ms) on alive interrupt for D0 entry",
\t\t\t   BTINTEL_DEFAULT_INTR_TIMEOUT_MS);

\t\t/* Trigger function level reset if the controller is in error
\t\t * state during resume() to bring back the controller to
\t\t * operational mode
\t\t */

\t\tdata->boot_stage_cache = btintel_pcie_rd_reg32(data,
\t\t\t\tBTINTEL_PCIE_CSR_BOOT_STAGE_REG);
\t\tif (btintel_pcie_in_d0(data) && !btintel_pcie_in_error(data) &&
\t\t    !btintel_pcie_in_device_halt(data)) {
\t\t\tdata->alive_intr_ctxt = BTINTEL_PCIE_D0;
\t\t\treturn 0;
\t\t}"""

    assert old_resume in text, "old_resume not found in btintel_pcie.c"
    text = text.replace(old_resume, new_resume, 1)

if "Do shared hardware reset" not in text:
    old_cfg = """\tdata->base_addr = pcim_iomap_region(pdev, 0, KBUILD_MODNAME);
\tif (IS_ERR(data->base_addr))
\t\treturn PTR_ERR(data->base_addr);

\terr = btintel_pcie_setup_irq(data);"""

    new_cfg = """\tdata->base_addr = pcim_iomap_region(pdev, 0, KBUILD_MODNAME);
\tif (IS_ERR(data->base_addr))
\t\treturn PTR_ERR(data->base_addr);

\t/* Do shared hardware reset to ensure a clean start before
\t * configuring interrupts (upstream 1465494e8d07).
\t */
\terr = btintel_pcie_reset_bt(data);
\tif (err)
\t\treturn err;

\terr = btintel_pcie_setup_irq(data);"""

    assert old_cfg in text, "old_cfg not found in btintel_pcie.c"
    text = text.replace(old_cfg, new_cfg, 1)

with open(p, "w", encoding="utf-8") as f:
    f.write(text)

print("btintel_pcie_s2idle_fix: ok")
PY
