# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 ssch71
#
# Sourced by the Rezoss customize.sh. On SM8550 (Hexagon V73) targets the
# stock Samsung Language Core 2.0.00.4 is converted at build time and shipped
# in place of the ROM stub, at the stock location. SM8250 targets get the CPU
# (llama.cpp) build with its GGUF files in the sllm/ folder next to the APK.
# Other targets keep the stub.
LC_ROOT="$MODPATH/languagecore"
LC_APK="system/priv-app/OfflineLanguageModel_stub/OfflineLanguageModel_stub.apk"
case "$TARGET_CODENAME" in
    dm1q|dm2q|dm3q|b5q|q5q)
        LOG "- Building Samsung Language Core 2.0.00.4 for Hexagon V73"
        LC_BUILD=$(mktemp -d "$TMP_DIR/languagecore.XXXXXX") || return 1
        mkdir -p "$LC_BUILD/system/priv-app/OfflineLanguageModel_stub" || return 1
        EVAL "bash \"$LC_ROOT/fetch_apk.sh\" \"$LC_BUILD/stock.apk\"" || return 1
        EVAL "bash \"$LC_ROOT/build_v73.sh\" \"$LC_BUILD/stock.apk\" \"$LC_BUILD/$LC_APK\"" || return 1
        rm -f "$LC_BUILD/stock.apk"
        ADD_TO_WORK_DIR "$LC_BUILD" "system" "$LC_APK" 0 0 644 "u:object_r:system_file:s0" || return 1
        SET_METADATA "system" "system/priv-app/OfflineLanguageModel_stub" 0 0 755 "u:object_r:system_file:s0" || return 1
        rm -rf "$LC_BUILD"
        SET_PROP "system" "ro.unica.local_llm" "languagecore" || return 1
        ;;
    c1q|c2q|r8q|x1q|y2q|z3q|gts7l|gts7lwifi)
        LOG "- Building Samsung Language Core 2.0.00.4 for the CPU (llama.cpp)"
        LC_BUILD=$(mktemp -d "$TMP_DIR/languagecore.XXXXXX") || return 1
        mkdir -p "$LC_BUILD/system/priv-app/OfflineLanguageModel_stub" || return 1
        EVAL "bash \"$LC_ROOT/fetch_apk.sh\" \"$LC_BUILD/stock.apk\"" || return 1
        EVAL "LC_BACKEND=cpu bash \"$LC_ROOT/build_v73.sh\" \"$LC_BUILD/stock.apk\" \"$LC_BUILD/$LC_APK\"" || return 1
        rm -f "$LC_BUILD/stock.apk"
        ADD_TO_WORK_DIR "$LC_BUILD" "system" "$LC_APK" 0 0 644 "u:object_r:system_file:s0" || return 1
        for f in "$LC_BUILD/system/priv-app/OfflineLanguageModel_stub/sllm/"*; do
            ADD_TO_WORK_DIR "$LC_BUILD" "system" "system/priv-app/OfflineLanguageModel_stub/sllm/${f##*/}" 0 0 644 "u:object_r:system_file:s0" || return 1
        done
        SET_METADATA "system" "system/priv-app/OfflineLanguageModel_stub" 0 0 755 "u:object_r:system_file:s0" || return 1
        SET_METADATA "system" "system/priv-app/OfflineLanguageModel_stub/sllm" 0 0 755 "u:object_r:system_file:s0" || return 1
        rm -rf "$LC_BUILD"
        # LC is a bound service, which leaves it in the background cpuset
        # (little cores only on SM8250): 5 s prompts and 4.7 s per token.
        APPLY_PATCH "system" "system/framework/services.jar" \
            "$LC_ROOT/services.jar/0001-Keep-Language-Core-out-of-the-background-cpuset.patch" || return 1
        SET_PROP "system" "ro.unica.local_llm" "languagecore" || return 1
        ;;
    *)
        # No supported backend here; keep the stub.
        ADD_TO_WORK_DIR "m3qxxx" "system" "$LC_APK" 0 0 644 "u:object_r:system_file:s0" || return 1
        ;;
esac
unset LC_ROOT LC_APK LC_BUILD
