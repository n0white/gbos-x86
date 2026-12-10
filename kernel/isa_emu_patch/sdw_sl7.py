#!/usr/bin/env python3
"""Surface Laptop 7 (Intel, Lunar Lake): SoundWire audio fixes for sound/soc/sdw_utils on 6.18. Run in gbos-kbuild:
    python3 kernel/isa_emu_patch/sdw_sl7.py [KERNEL_SRC]        (default /build/src)
The rebuilt modules are snd-soc-sdw-utils.ko and snd-soc-sof-sdw.ko (no kernel change needed). Idempotent; an anchor that is not
found exactly once aborts without touching the file.

The laptop has an RT721 jack codec (link 3) and RT1320 amp(s) (link 0); the BIOS declares TWO RT1320 but only one exists.
 1. soc_sdw_rt_amp.c: asoc_sdw_rt_amp_exit() put_device()s the amp devices without clearing the pointers; when it runs again for the
    same card the refcount is dropped twice ("refcount_t: saturated; leaking memory", then "refcount_t: underflow; use-after-free"
    in dmesg). Upstream master clears them.
 2. soc_sdw_utils.c: DAI link names only get the DAI-type suffix (SimpleJack/SmartAmp/...) when one link carries several DAIs, but
    sof_sdw_get_tplg_files() maps links to the sof-sdca-*.tplg function topologies by that suffix: without it no analog PCM exists.
 3. soc_sdw_utils.c: skip BIOS-declared peripherals that never attached (the ghost RT1320); keep num_devs, which sof_sdw sized
    codec_conf by, in step (else WARN_ON(codec_conf != card->codec_conf + card->num_configs)).
 4. soc_sdw_utils.c & soc_sdw_rt_dmic.c: expose the RT1320 DMIC capture DAI (rt1320-aif2) and count SDCA SmartMic functions
    in card->components (cfg-mics) so the Surface Laptop 7 internal microphone array registers as an ALSA capture PCM.
 5. soc_sdw_utils.c: adding rt1320-aif2 (MIC) makes sof/intel/hda.c set is_amp=false and drop the -1/-2 suffix from name_prefix,
    causing asoc_sdw_rt_amp_spk_rtd_init() to return -EINVAL (-22); restore -<N> on RT1320 so both amp and mixer_paths match."""
import sys

root = (sys.argv[1] if len(sys.argv) > 1 else '/build/src').rstrip('/')
AMP = 'sound/soc/sdw_utils/soc_sdw_rt_amp.c'
DMIC = 'sound/soc/sdw_utils/soc_sdw_rt_dmic.c'
UTL = 'sound/soc/sdw_utils/soc_sdw_utils.c'


def edit(path, old, new, label):
    p = root + '/' + path
    s = open(p).read()
    if new in s:
        print('already applied: ' + label)
        return
    if s.count(old) != 1:
        sys.exit('ANCHOR NOT FOUND exactly once for: ' + label + ' in ' + path)
    open(p, 'w').write(s.replace(old, new))
    print('applied: ' + label)


edit(AMP,
     "\tif (ctx->amp_dev1) {\n\t\tdevice_remove_software_node(ctx->amp_dev1);\n\t\tput_device(ctx->amp_dev1);\n\t}\n\n"
     "\tif (ctx->amp_dev2) {\n\t\tdevice_remove_software_node(ctx->amp_dev2);\n\t\tput_device(ctx->amp_dev2);\n\t}\n",
     "\tif (ctx->amp_dev1) {\n\t\tdevice_remove_software_node(ctx->amp_dev1);\n\t\tput_device(ctx->amp_dev1);\n\t\tctx->amp_dev1 = NULL;\n\t}\n\n"
     "\tif (ctx->amp_dev2) {\n\t\tdevice_remove_software_node(ctx->amp_dev2);\n\t\tput_device(ctx->amp_dev2);\n\t\tctx->amp_dev2 = NULL;\n\t}\n",
     'rt_amp_exit clears the amp_dev pointers')

edit(UTL,
     "\t\tctx->append_dai_type |= (num_link_dailinks > 1);\n",
     "\t\tctx->append_dai_type |= (num_link_dailinks > 0);\n",
     'always append the DAI type to link names')

edit(UTL,
     "int asoc_sdw_parse_sdw_endpoints(struct snd_soc_card *card,\n",
     "/* gbOS: BIOS-declared SoundWire peripheral that never enumerated (ghost amp on Surface Laptop 7 Intel) */\n"
     "static bool asoc_sdw_peripheral_unattached(const char *name)\n"
     "{\n"
     "\tstruct device *sdw_dev = bus_find_device_by_name(&sdw_bus_type, NULL, name);\n"
     "\tstruct sdw_slave *slave;\n"
     "\tbool unattached;\n"
     "\n"
     "\tif (!sdw_dev)\n"
     "\t\treturn false;\n"
     "\n"
     "\tslave = dev_to_sdw_dev(sdw_dev);\n"
     "\tunattached = slave->status == SDW_SLAVE_UNATTACHED;\n"
     "\tput_device(sdw_dev);\n"
     "\n"
     "\treturn unattached;\n"
     "}\n"
     "\n"
     "int asoc_sdw_parse_sdw_endpoints(struct snd_soc_card *card,\n",
     'helper asoc_sdw_peripheral_unattached')

edit(UTL,
     "\t\t\tcodec_name = asoc_sdw_get_codec_name(dev, codec_info, adr_link, i);\n"
     "\t\t\tif (!codec_name)\n"
     "\t\t\t\treturn -ENOMEM;\n",
     "\t\t\tcodec_name = asoc_sdw_get_codec_name(dev, codec_info, adr_link, i);\n"
     "\t\t\tif (!codec_name)\n"
     "\t\t\t\treturn -ENOMEM;\n"
     "\n"
     "\t\t\tif (asoc_sdw_peripheral_unattached(codec_name)) {\n"
     "\t\t\t\tdev_info(dev, \"gbos: %s is declared by the BIOS but not attached, skipping it\\n\",\n"
     "\t\t\t\t\t codec_name);\n"
     "\t\t\t\t(*num_devs)--; /* keep the codec_conf count in step with what is really added */\n"
     "\t\t\t\tcontinue;\n"
     "\t\t\t}\n",
     'skip unattached peripherals when building DAI links')

edit(UTL,
     "\tint num_dais = 0;\n"
     "\tint i, j;\n"
     "\tint ret;\n",
     "\tint num_dais = 0;\n"
     "\tint rt1320_idx = 0;\n"
     "\tint i, j;\n"
     "\tint ret;\n",
     'track RT1320 peripheral index across SoundWire links')

edit(UTL,
     "\t\t\tif (!codec_info)\n"
     "\t\t\t\treturn -EINVAL;\n",
     "\t\t\tif (!codec_info)\n"
     "\t\t\t\treturn -EINVAL;\n\n"
     "\t\t\tif (codec_info->part_id == 0x1320)\n"
     "\t\t\t\trt1320_idx++;\n",
     'increment RT1320 amp index before skipping unattached peers')

edit(UTL,
     "\t\t\tsoc_end->name_prefix = adr_dev->name_prefix;\n",
     "\t\t\t/* Adding rt1320-aif2 makes hda.c clear is_amp and omit -1/-2; restore it so rt_amp and mixer_paths match. */\n"
     "\t\t\tif (codec_info->part_id == 0x1320 && !strchr(adr_dev->name_prefix, '-')) {\n"
     "\t\t\t\tsoc_end->name_prefix = devm_kasprintf(dev, GFP_KERNEL, \"%s-%d\",\n"
     "\t\t\t\t\t\t\t      adr_dev->name_prefix, rt1320_idx);\n"
     "\t\t\t\tif (!soc_end->name_prefix)\n"
     "\t\t\t\t\treturn -ENOMEM;\n"
     "\t\t\t} else {\n"
     "\t\t\t\tsoc_end->name_prefix = adr_dev->name_prefix;\n"
     "\t\t\t}\n",
     'restore -<N> suffix on RT1320 name_prefix')

edit(UTL,
     "\t\t.part_id = 0x1320,\n"
     "\t\t.name_prefix = \"rt1320\",\n"
     "\t\t.dais = {\n"
     "\t\t\t{\n"
     "\t\t\t\t.direction = {true, false},\n"
     "\t\t\t\t.dai_name = \"rt1320-aif1\",\n"
     "\t\t\t\t.component_name = \"rt1320\",\n"
     "\t\t\t\t.dai_type = SOC_SDW_DAI_TYPE_AMP,\n"
     "\t\t\t\t.dailink = {SOC_SDW_AMP_OUT_DAI_ID, SOC_SDW_UNUSED_DAI_ID},\n"
     "\t\t\t\t.init = asoc_sdw_rt_amp_init,\n"
     "\t\t\t\t.exit = asoc_sdw_rt_amp_exit,\n"
     "\t\t\t\t.rtd_init = asoc_sdw_rt_amp_spk_rtd_init,\n"
     "\t\t\t\t.controls = generic_spk_controls,\n"
     "\t\t\t\t.num_controls = ARRAY_SIZE(generic_spk_controls),\n"
     "\t\t\t\t.widgets = generic_spk_widgets,\n"
     "\t\t\t\t.num_widgets = ARRAY_SIZE(generic_spk_widgets),\n"
     "\t\t\t},\n"
     "\t\t},\n"
     "\t\t.dai_num = 1,\n",
     "\t\t.part_id = 0x1320,\n"
     "\t\t.name_prefix = \"rt1320\",\n"
     "\t\t.dais = {\n"
     "\t\t\t{\n"
     "\t\t\t\t.direction = {true, false},\n"
     "\t\t\t\t.dai_name = \"rt1320-aif1\",\n"
     "\t\t\t\t.component_name = \"rt1320\",\n"
     "\t\t\t\t.dai_type = SOC_SDW_DAI_TYPE_AMP,\n"
     "\t\t\t\t.dailink = {SOC_SDW_AMP_OUT_DAI_ID, SOC_SDW_UNUSED_DAI_ID},\n"
     "\t\t\t\t.init = asoc_sdw_rt_amp_init,\n"
     "\t\t\t\t.exit = asoc_sdw_rt_amp_exit,\n"
     "\t\t\t\t.rtd_init = asoc_sdw_rt_amp_spk_rtd_init,\n"
     "\t\t\t\t.controls = generic_spk_controls,\n"
     "\t\t\t\t.num_controls = ARRAY_SIZE(generic_spk_controls),\n"
     "\t\t\t\t.widgets = generic_spk_widgets,\n"
     "\t\t\t\t.num_widgets = ARRAY_SIZE(generic_spk_widgets),\n"
     "\t\t\t},\n"
     "\t\t\t{\n"
     "\t\t\t\t/* RT1320 DMIC inputs (DP8/DP10): Surface Laptop 7 internal mic array hangs off the amp (SmartMic) */\n"
     "\t\t\t\t.direction = {false, true},\n"
     "\t\t\t\t.dai_name = \"rt1320-aif2\",\n"
     "\t\t\t\t.component_name = \"rt1320\",\n"
     "\t\t\t\t.dai_type = SOC_SDW_DAI_TYPE_MIC,\n"
     "\t\t\t\t.dailink = {SOC_SDW_UNUSED_DAI_ID, SOC_SDW_DMIC_DAI_ID},\n"
     "\t\t\t\t.rtd_init = asoc_sdw_rt_dmic_rtd_init,\n"
     "\t\t\t\t.widgets = generic_dmic_widgets,\n"
     "\t\t\t\t.num_widgets = ARRAY_SIZE(generic_dmic_widgets),\n"
     "\t\t\t},\n"
     "\t\t},\n"
     "\t\t.dai_num = 2,\n",
     'add RT1320 DMIC DAI (rt1320-aif2)')

edit(DMIC,
     "#include <linux/device.h>\n"
     "#include <linux/errno.h>\n"
     "#include <sound/soc.h>\n"
     "#include <sound/soc-acpi.h>\n"
     "#include <sound/soc_sdw_utils.h>\n",
     "#include <linux/device.h>\n"
     "#include <linux/errno.h>\n"
     "#include <linux/soundwire/sdw.h>\n"
     "#include <linux/soundwire/sdw_type.h>\n"
     "#include <sound/soc.h>\n"
     "#include <sound/soc-acpi.h>\n"
     "#include <sound/soc_sdw_utils.h>\n"
     "#include <sound/sdca_function.h>\n",
     'rt_dmic SoundWire/SDCA headers')

edit(DMIC,
     "\tstruct snd_soc_card *card = rtd->card;\n"
     "\tstruct snd_soc_component *component;\n"
     "\tchar *mic_name;\n",
     "\tstruct snd_soc_card *card = rtd->card;\n"
     "\tstruct snd_soc_component *component;\n"
     "\tstruct sdw_slave *sdw_peripheral = NULL;\n"
     "\tchar *mic_name;\n"
     "\tint rt1320_dmic_num = 0, part_id, i;\n",
     'rt_dmic SmartMic counter locals')

edit(DMIC,
     "\tcard->components = devm_kasprintf(card->dev, GFP_KERNEL,\n"
     "\t\t\t\t\t  \"%s mic:%s\", card->components,\n"
     "\t\t\t\t\t  mic_name);\n",
     "\tif (component->dev->bus == &sdw_bus_type)\n"
     "\t\tsdw_peripheral = dev_to_sdw_dev(component->dev);\n"
     "\tif (sdw_peripheral &&\n"
     "\t    (sdw_peripheral->id.part_id == 0x1320 || sdw_peripheral->id.part_id == 0x1321)) {\n"
     "\t\tpart_id = sdw_peripheral->id.part_id;\n"
     "\t\tfor_each_card_components(card, component) {\n"
     "\t\t\tif (component->dev->bus != &sdw_bus_type)\n"
     "\t\t\t\tcontinue;\n"
     "\t\t\tsdw_peripheral = dev_to_sdw_dev(component->dev);\n"
     "\t\t\tif (sdw_peripheral->id.part_id != part_id)\n"
     "\t\t\t\tcontinue;\n"
     "\t\t\tfor (i = 0; i < sdw_peripheral->sdca_data.num_functions; i++) {\n"
     "\t\t\t\tif (sdw_peripheral->sdca_data.function[i].type ==\n"
     "\t\t\t\t    SDCA_FUNCTION_TYPE_SMART_MIC) {\n"
     "\t\t\t\t\trt1320_dmic_num++;\n"
     "\t\t\t\t\tbreak;\n"
     "\t\t\t\t}\n"
     "\t\t\t}\n"
     "\t\t}\n"
     "\t\tcard->components = devm_kasprintf(card->dev, GFP_KERNEL,\n"
     "\t\t\t\t\t\t  \"%s mic:%s cfg-mics:%d\", card->components,\n"
     "\t\t\t\t\t\t  mic_name, rt1320_dmic_num);\n"
     "\t} else {\n"
     "\t\tcard->components = devm_kasprintf(card->dev, GFP_KERNEL,\n"
     "\t\t\t\t\t\t  \"%s mic:%s\", card->components,\n"
     "\t\t\t\t\t\t  mic_name);\n"
     "\t}\n",
     'rt_dmic count RT1320 SmartMic cfg-mics')
print('OK')
