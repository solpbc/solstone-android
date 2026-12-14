// SPDX-License-Identifier: AGPL-3.0-only
#pragma once
#include "download.h"
#include "Import.h"
#include "folder.h"
#include <stddef.h>
#include <stdint.h>

// Borrowed input. JSON 1, CSV 2, TSV 3, HTML 4.
// No match 0, transcript 1, unreadable 2, bridge error -1.
int32_t solstone_recognize(int32_t format, const uint8_t *data, size_t len);

// Presentation decision. Unknown codes return -1.
// Bits 0-2 effect, bit 3 accept, bit 4 remember.
int32_t solstone_notice_decide(
    int32_t scope_changed,
    int32_t same_scope,
    int32_t revision,
    int32_t arrival,
    int32_t disposition,
    int32_t alert,
    int32_t read,
    int32_t explicit_unread,
    int32_t settled,
    int32_t outstanding,
    int32_t permission,
    int32_t preference,
    int32_t foreground);
