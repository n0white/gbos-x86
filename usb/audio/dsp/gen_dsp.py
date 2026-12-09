#!/usr/bin/env python3
"""Generate libdras dsp.ini presets for Microsoft Surface Laptop 7 (Intel Lunar Lake).

Derived from the official Microsoft Windows Surface Laptop 7th Edition Intel
driver package (SurfaceAPOExtension 1.216.67.0: SurfaceAPO_3072.json '830_QUN_C'
for 13.8-inch / 2304x1536, and SurfaceAPO_3074.json '830_QUN_D' for 15-inch /
2496x1664). Each eq2 stage specifies independent Left and Right channel biquads
to preserve Microsoft's asymmetric chassis calibration and 4.9/5.2 kHz notch,
paired with 3-band DRC matching VolumeDepMBDRC4.

libdras EQ2::new_from_ini_sequence (0x1253b0):
  8 interleaved floats per stage: (type_L, freq_L, Q_L, gain_L, type_R, freq_R, Q_R, gain_R)
libdras DRCParams::new_from_ini_sequence (0x1622f0):
  input_4 = emphasis_disabled (1 disables +12 dB HF pre-emphasis)
  followed by 3 bands x 8 floats:
  (f_crossover, enable, threshold_dB, knee_dB, ratio, attack_s, release_s, boost_dB)
"""
from pathlib import Path

T = {
    'none': 0,
    'lowpass': 1,
    'highpass': 2,
    'bandpass': 3,
    'lowshelf': 4,
    'highshelf': 5,
    'peaking': 6,
    'notch': 7,
    'allpass': 8,
}


def eq2_interleaved(stages):
    lines = []
    n = 4
    for st in stages:
        if len(st) == 2 and isinstance(st[0], (tuple, list)):
            left, right = st
        else:
            left = right = st
        for ch in (left, right):
            ftype, freq, q, gain = ch
            for val in (T[ftype], freq, q, gain):
                lines.append(f"input_{n}={val}")
                n += 1
    return "\n".join(lines)


def drc_3band(bands):
    # input_4=1 disables the built-in high-frequency pre-emphasis.
    lines = ["input_4=1"]
    n = 5
    for f, en, thr, knee, ratio, att, rel, boost in bands:
        for val in (f, en, thr, knee, ratio, att, rel, boost):
            lines.append(f"input_{n}={val}")
            n += 1
    return "\n".join(lines)


def build(label, stages, bands):
    s = (
        f"; gbos Surface Laptop 7 speaker profile: {label} (Windows SurfaceAPO port)\n"
        "[src]\n"
        "label=source\n"
        "device=speaker\n"
        "output_0={w0:0}\n"
        "output_1={w0:1}\n\n"
        "[eq]\n"
        "label=eq2\n"
        "input_0={w0:0}\n"
        "input_1={w0:1}\n"
        "output_2={w1:0}\n"
        "output_3={w1:1}\n"
        + eq2_interleaved(stages) + "\n\n"
    )
    last = "w1"
    if bands:
        s += (
            "[comp]\n"
            "label=drc\n"
            "input_0={w1:0}\n"
            "input_1={w1:1}\n"
            "output_2={w2:0}\n"
            "output_3={w2:1}\n"
            + drc_3band(bands) + "\n\n"
        )
        last = "w2"
    s += (
        "[snk]\n"
        "label=sink\n"
        "device=speaker\n"
        f"input_0={{{last}:0}}\n"
        f"input_1={{{last}:1}}\n"
    )
    return s


# Asymmetric L/R 7-stage biquad fits (< 0.4 dB RMSE vs full 11-stage Windows MFX+EFX+VolumeDep)
# paired with VolumeDepMBDRC4-derived 3-band dynamics (120 Hz / 800 Hz crossovers).
PROFILES = {
    # 13.8-inch Surface Laptop 7 (830_QUN_C / SUBSYS_307210EC)
    'balanced': (
        [
            (('highpass', 117.0, 0.92, 0.0), ('highpass', 117.0, 0.88, 0.0)),
            (('lowshelf', 351.8, 1.94, 2.25), ('lowshelf', 347.6, 1.83, 2.4)),
            (('peaking', 665.2, 0.68, -7.42), ('peaking', 638.5, 0.75, -7.2)),
            (('peaking', 2478.9, 2.19, 2.98), ('peaking', 1762.3, 0.57, -0.93)),
            (('peaking', 4782.9, 1.18, -11.3), ('peaking', 5130.6, 1.10, -10.1)),
            (('highshelf', 9102.7, 0.40, 0.45), ('peaking', 9062.9, 2.04, 2.33)),
            (('peaking', 8999.7, 3.78, 3.38), ('highshelf', 9657.6, 2.29, 2.77)),
        ],
        [
            (0, 1, -10, 12, 2.0, 0.010, 0.10, 2.5),
            (120, 1, -8, 12, 1.7, 0.010, 0.10, 3.0),
            (800, 1, -7, 10, 1.5, 0.002, 0.10, 1.0),
        ],
    ),
    'bass': (
        [
            (('highpass', 127.8, 1.32, 0.0), ('highpass', 127.8, 1.31, 0.0)),
            (('lowshelf', 348.9, 1.79, 3.83), ('lowshelf', 345.5, 1.81, 3.83)),
            (('peaking', 710.8, 0.72, -6.90), ('peaking', 715.1, 0.74, -6.90)),
            (('peaking', 2522.8, 1.84, 3.12), ('peaking', 2575.9, 2.29, -0.93)),
            (('peaking', 4900.0, 1.09, -10.78), ('peaking', 5100.0, 1.11, -10.10)),
            (('highshelf', 5867.0, 1.23, 2.32), ('peaking', 8961.7, 1.35, 3.38)),
            (('peaking', 9107.0, 3.74, 2.10), ('highshelf', 9657.6, 1.96, 3.90)),
        ],
        [
            (0, 1, -10, 12, 2.0, 0.010, 0.10, 2.0),
            (120, 1, -8, 12, 1.7, 0.010, 0.10, 3.0),
            (800, 1, -7, 10, 1.5, 0.002, 0.10, 0.5),
        ],
    ),
    'vocal': (
        [
            (('highpass', 122.0, 0.86, 0.0), ('highpass', 122.6, 0.88, 0.0)),
            (('lowshelf', 344.6, 1.79, 1.35), ('lowshelf', 349.4, 1.67, 1.27)),
            (('peaking', 579.2, 0.76, -8.25), ('peaking', 583.4, 0.74, -8.40)),
            (('peaking', 2320.3, 1.51, 4.55), ('peaking', 1771.5, 1.52, 1.70)),
            (('peaking', 5038.7, 0.95, -11.75), ('peaking', 5117.0, 1.01, -10.55)),
            (('highshelf', 5346.0, 2.21, 0.45), ('peaking', 8042.0, 2.71, 1.35)),
            (('peaking', 7955.2, 2.33, 2.33), ('highshelf', 9335.8, 2.43, 2.48)),
        ],
        [
            (0, 1, -12, 12, 1.8, 0.010, 0.10, 1.0),
            (120, 1, -10, 12, 1.8, 0.008, 0.10, 3.5),
            (800, 1, -8, 10, 1.6, 0.002, 0.10, 1.5),
        ],
    ),
    # 15-inch Surface Laptop 7 (830_QUN_D / SUBSYS_307410EC)
    '15_balanced': (
        [
            (('highpass', 117.0, 0.89, 0.0), ('highpass', 116.9, 0.91, 0.0)),
            (('lowshelf', 349.6, 1.90, 2.40), ('lowshelf', 347.6, 1.92, 2.33)),
            (('peaking', 669.2, 0.67, -7.35), ('peaking', 665.1, 0.69, -7.35)),
            (('peaking', 1994.0, 1.16, 0.60), ('peaking', 1982.4, 1.33, 0.38)),
            (('peaking', 4811.8, 1.17, -15.80), ('peaking', 5200.0, 1.00, -13.53)),
            (('highshelf', 4039.1, 0.88, 0.70), ('highshelf', 6018.2, 1.17, 0.45)),
            (('highshelf', 8241.7, 2.67, 3.35), ('highshelf', 8260.0, 2.97, 2.50)),
        ],
        [
            (0, 1, -10, 12, 2.0, 0.010, 0.10, 2.5),
            (120, 1, -8, 12, 1.7, 0.010, 0.10, 3.0),
            (800, 1, -7, 10, 1.5, 0.002, 0.10, 1.0),
        ],
    ),
    '15_bass': (
        [
            (('highpass', 127.8, 1.31, 0.0), ('highpass', 127.8, 1.32, 0.0)),
            (('lowshelf', 345.5, 1.79, 3.83), ('lowshelf', 347.6, 1.81, 3.75)),
            (('peaking', 701.2, 0.76, -6.83), ('peaking', 706.7, 0.74, -6.83)),
            (('peaking', 1671.9, 1.12, 0.00), ('peaking', 1672.0, 1.12, 0.00)),
            (('peaking', 4811.8, 1.22, -16.02), ('peaking', 5199.8, 0.99, -12.33)),
            (('highshelf', 5149.0, 0.75, 2.50), ('highshelf', 6426.2, 1.75, 1.65)),
            (('highshelf', 8291.2, 2.75, 3.35), ('highshelf', 8360.0, 3.36, 2.50)),
        ],
        [
            (0, 1, -10, 12, 2.0, 0.010, 0.10, 2.0),
            (120, 1, -8, 12, 1.7, 0.010, 0.10, 3.0),
            (800, 1, -7, 10, 1.5, 0.002, 0.10, 0.5),
        ],
    ),
    '15_vocal': (
        [
            (('highpass', 123.4, 0.86, 0.0), ('highpass', 121.9, 0.85, 0.0)),
            (('lowshelf', 352.8, 1.55, 1.50), ('lowshelf', 342.6, 1.62, 1.35)),
            (('peaking', 578.4, 0.73, -8.33), ('peaking', 581.9, 0.78, -8.40)),
            (('peaking', 1805.8, 1.46, 2.40), ('peaking', 1983.6, 1.18, 2.70)),
            (('peaking', 5193.2, 1.04, -16.10), ('peaking', 5373.1, 0.78, -13.37)),
            (('highshelf', 5271.0, 1.98, 1.68), ('highshelf', 6059.7, 2.94, 0.75)),
            (('highshelf', 8281.9, 2.92, 2.45), ('highshelf', 8209.5, 3.40, 2.27)),
        ],
        [
            (0, 1, -12, 12, 1.8, 0.010, 0.10, 1.0),
            (120, 1, -10, 12, 1.8, 0.008, 0.10, 3.5),
            (800, 1, -8, 10, 1.6, 0.002, 0.10, 1.5),
        ],
    ),
}

out_dir = Path(__file__).resolve().parent
for key, (stages, bands) in PROFILES.items():
    (out_dir / f"dsp_{key}.ini").write_text(build(key, stages, bands), encoding='utf-8', newline='\n')
