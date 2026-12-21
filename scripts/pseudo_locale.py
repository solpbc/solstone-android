#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (c) 2026 sol pbc
"""Dev/test-only en-XA pre-interpolation pseudo-locale gate for Android phone and Wear OS."""

from __future__ import annotations

import argparse
import base64
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
CAT_META = ROOT / "i18n/catalog/meta"
CAT_GEN = ROOT / "i18n/generated"
MESSAGES_JSON = ROOT / "i18n/messages.json"
COMPILER_JSON = ROOT / "i18n/compiler.json"

PRINTF_RE = re.compile(r"%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[bBhHsScCdoxXeEfgGaAtT%]")
ALPHA_RUN_RE = re.compile(r"[A-Za-z][A-Za-z0-9'\u2019-]*")
FIXED_MARKS_RE = re.compile(
    r"(?:https?://[^\s,);]+|github\.com/solpbc/solstone-android|solpbc\.org/privacy|support\.solstone\.app|solstone\.me|sol pbc|solstone|vit)"
)
VOWEL_MAP = str.maketrans({
    "a": "áá",
    "e": "éé",
    "i": "íí",
    "o": "óó",
    "u": "úú",
    "A": "ÁÁ",
    "E": "ÉÉ",
    "I": "ÍÍ",
    "O": "ÓÓ",
    "U": "ÚÚ",
})

REQUIRED_SCENARIOS = {
    "formfactor-phone": [
        "catalog.phone.all",
        "catalog.phone.selectors",
        "catalog.phone.plurals",
        "catalog.phone.legal",
        "canary.pre_interpolation",
        "core.pl.decode_about",
        "core.pl.about_line",
        "core.spool.gap_notice",
        "core.screenshots.plan",
        "core.push.presentation",
        "core.watch_courier.model",
        "harness.facts_and_reasons",
        "harness.migration_copy",
        "shared.qr_pairing",
        "phone.status_model",
        "phone.status_snapshot",
        "phone.paired_summary",
        "phone.source_detail",
        "phone.source_glyph",
        "phone.source_labels",
        "phone.intake_format",
        "phone.intake_notification",
        "phone.widget_model",
        "phone.widget_layout",
        "phone.deck",
        "phone.deck_partition",
        "phone.greeting",
        "phone.unknown_journal",
        "phone.web_tile",
        "phone.local_start",
        "phone.shared_source",
        "phone.support_report",
        "phone.about_facts",
        "phone.shelf_check",
        "phone.sources_catalog",
        "phone.folders",
        "phone.calendar",
        "phone.obsidian",
        "phone.screenshots",
        "phone.import",
        "phone.journal_mark",
        "platform.fgs.notification",
    ],
    "apps-phone": [
        "canary.pre_interpolation",
        "app.owner_facts",
        "app.approval_sheet",
        "app.share_type_word",
        "app.import_pane_source",
        "app.import_notification",
        "app.export_notification",
        "app.journal_join_held",
        "app.shortcuts_and_tile",
        "app.glow_guide",
        "app.web_tile_bar",
        "app.watch_source_builder",
        "app.garmin_watch_page",
    ],
    "apps-wear": [
        "catalog.wear.all",
        "catalog.wear.plurals",
        "canary.pre_interpolation",
        "wear.face_presenter",
        "wear.session_copy",
        "wear.elapsed_format",
        "wear.extra_messages",
        "wear.glow",
    ],
}

MIN_PHONE_KEYS = 1080
MIN_WEAR_KEYS = 390

# Known legacy slot debt requiring a coordinated new catalog identity with the
# matching cross-platform string; remove entries once replaced.
KNOWN_PROTECTED_SLOT_DEBT = {
    "android.unknownjournal.bodyaddress:whatanswered",
    "android.pairing.journal.s.computer.open.network:networklabel",
    "android.pairing.journal.s.computer.open.network:pairadevice",
}

# Known consent/legal context verbatim-domain debt owned by legal review.
KNOWN_CONTEXT_VERBATIM_DEBT = {
    "android.legal.english.notice:support.solstone.app",
}

# Surgical allowlist only: fixed brand marks, URLs, and distinctive synthetic
# fixture tokens. Common English UI words must never be added here.
ALLOWED_EXACT = {
    "solstone",
    "vit",
    "solstone.me",
    "arm64",
    "x86_64",
    "FixtureAlpha",
    "FixtureBeta",
    "FixtureVault",
    "FixtureDevice",
    "FixtureCalendar",
    "FixtureFile",
    "FixtureQuery",
    "FixtureReason",
    "FixtureMaterial",
    "FixtureDetail",
    "FixtureError",
    "FixtureServerMsg",
    "FixtureClock",
    "FixtureSpan",
    "FixtureFolder",
    "FixtureName",
    "FixtureBuild",
    "FixtureOs",
    "FixtureArch",
    "FixtureVersion",
    "FixtureAddress",
    "FixtureMark",
    "FixtureWord",
    "FixtureColor",
    "FixtureIcon",
    "FixturePackage",
    "FixtureUri",
    "FixtureHost",
    "FixtureId",
    "FixtureArgAlpha",
    "FixtureArgBeta",
    "FixtureObsidian",
    "FixtureKind",
    "FixtureSource",
    "FixtureGapReason",
    "FixtureEpoch",
    "FixtureHandle",
    "FixtureClient",
    "FixtureTitle",
    "FixtureNote",
    "FixtureConv",
    "FixtureSync",
    "FixtureImp",
    "FixtureEmail",
    "FixtureRel",
    "FixtureDur",
    "FixtureDist",
    "FixturePct",
    "FixtureCount",
    "FixtureMonth",
    "FixtureZone",
    "FixtureKey",
    "FixtureValue",
    "FixtureLabel",
    "FixtureStatus",
    "FixtureUrl",
    "FixtureDay",
    "FixtureSent",
    "FixtureTotal",
    "FixtureDone",
    "FixtureSpace",
    "FixtureAvail",
    "FixtureTarget",
    "FixtureRoute",
    "FixtureFresh",
    "FixtureWarningVault",
    "FixtureWarningDevice",
    "FixtureWarningDate",
    "FixtureTile",
    "FixtureOrigin",
    "FixtureItem",
    "FixtureUnit",
    "FixtureApp",
    "FixtureLimit",
    "FixtureKb",
    "FixtureMb",
    "FixtureGb",
    "FixtureDate",
    "FixtureTime",
    "FixtureYear",
    "FixtureSec",
    "FixtureMin",
    "FixtureHr",
    "FixtureSummary",
    "FixtureLine",
    "FixtureText",
    "FixtureBody",
    "FixtureCaption",
    "FixtureSub",
    "FixtureHeading",
    "FixtureLink",
    "FixturePath",
    "FixtureExt",
    "FixtureMime",
    "FixtureCode",
    "FixturePayload",
    "FixtureProof",
    "FixtureStamp",
    "FixtureAge",
    "FixtureLang",
    "FixtureLocale",
    "FixtureFmt",
    "FixtureFlag",
    "FixtureEntry",
    "FixtureRow",
    "FixtureSlot",
    "FixtureTag",
    "FixtureRef",
    "FixtureHash",
    "FixtureSig",
    "FixtureFp",
    "FixturePin",
    "FixtureCheck",
    "FixtureProbe",
    "FixturePass",
    "FixtureFail",
    "FixtureMsg",
    "FixtureAction",
    "FixtureResult",
    "FixtureState",
    "FixtureMode",
    "FixtureType",
    "FixtureKindA",
    "FixtureKindB",
    "FixtureSourceA",
    "FixtureSourceB",
    "FixtureSyncSlug",
    "FixtureImpSlug",
    "FixtureOtherDevice",
    "FixtureExample",
    "fixture-host",
}

# Verified in --self-test: none of these common English words may ever enter ALLOWED_EXACT.
FORBIDDEN_IN_ALLOWLIST = {
    "android",
    "watch",
    "audio",
    "camera",
    "location",
    "screen",
    "calendar",
    "obsidian",
    "screenshots",
    "folders",
    "import",
    "glow",
    "Tiles",
    "sol",
    "status",
    "unavailable",
    "running",
    "pause",
    "resume",
    "cancel",
    "settings",
    "ok",
    "on",
    "off",
    "unknown",
    "error",
    "loading",
    "connected",
    "waiting",
    "syncing",
    "journal",
    "phone",
    "device",
    "not",
    "paired",
    "privacy",
    "support",
    "app",
    "by",
    "us",
    "example",
    "invalid",
    "fixture",
    "org",
    "com",
    "github",
    "licenses",
    "creativecommons",
    "solpbc",
    "HTTPS",
    "URL",
    "KB",
    "MB",
    "GB",
    "TB",
    "UTC",
    "pbc",
}
ALLOWED_PHRASES = (
    "sol pbc",
    "github.com/solpbc/solstone-android",
    "solpbc.org/privacy",
    "support.solstone.app",
    "https://creativecommons.org/licenses/by/3.0/us/",
    "fixture-host.example",
    "example.invalid",
    "solstone.me",
    "arm64",
    "x86_64",
)


def native_text(raw: str) -> str:
    if raw.startswith('"') and raw.endswith('"'):
        raw = raw[1:-1]
    return re.sub(
        r"\\(u[0-9a-fA-F]{4}|.)",
        lambda m: chr(int(m[1][1:], 16))
        if m[1].startswith("u")
        else {"n": "\n", "t": "\t"}.get(m[1], m[1]),
        raw,
    )


def expand_vowels_preserving_marks(chunk: str) -> str:
    out: list[str] = []
    pos = 0
    for m in FIXED_MARKS_RE.finditer(chunk):
        out.append(chunk[pos : m.start()].translate(VOWEL_MAP))
        out.append(m.group(0))
        pos = m.end()
    out.append(chunk[pos:].translate(VOWEL_MAP))
    return "".join(out)


def pseudo_localize_template(template: str, *, legal_verbatim: bool = False) -> str:
    """Wrap each static alphabetic text node in ⟦...⟧ BEFORE printf interpolation."""
    if legal_verbatim:
        return template
    out: list[str] = []
    pos = 0
    for m in PRINTF_RE.finditer(template):
        seg = template[pos : m.start()]
        if seg:
            if any(ch.isalpha() for ch in seg):
                out.append("⟦" + expand_vowels_preserving_marks(seg) + "⟧")
            else:
                out.append(seg)
        out.append(m.group(0))
        pos = m.end()
    tail = template[pos:]
    if tail:
        if any(ch.isalpha() for ch in tail):
            out.append("⟦" + expand_vowels_preserving_marks(tail) + "⟧")
        else:
            out.append(tail)
    return "".join(out)


def strip_bracketed(text: str) -> str:
    out: list[str] = []
    depth = 0
    for ch in text:
        if ch == "⟦":
            depth += 1
        elif ch == "⟧":
            if depth > 0:
                depth -= 1
                if depth == 0:
                    out.append(" ")
        elif depth == 0:
            out.append(ch)
    return "".join(out)


def unbalanced_brackets(text: str) -> bool:
    depth = 0
    for ch in text:
        if ch == "⟦":
            depth += 1
        elif ch == "⟧":
            depth -= 1
            if depth < 0:
                return True
    return depth != 0


def unallowlisted_runs(text: str) -> list[str]:
    if unbalanced_brackets(text):
        return ["<unbalanced-brackets>"]
    outside = strip_bracketed(text)
    for phrase in ALLOWED_PHRASES:
        outside = outside.replace(phrase, " ")
    hits: list[str] = []
    for m in ALPHA_RUN_RE.finditer(outside):
        tok = m.group(0)
        if tok in ALLOWED_EXACT:
            continue
        if len(tok) == 1:
            continue
        hits.append(tok)
    return hits


def load_xml_bundle(bundle_dir: Path) -> dict[tuple[str, str], str]:
    entries: dict[tuple[str, str], str] = {}
    strings_xml = bundle_dir / "values/strings.xml"
    root = ET.parse(strings_xml).getroot()
    for el in root:
        name = el.attrib["name"]
        if el.tag == "string":
            entries[(name, "other")] = native_text(el.text or "")
        elif el.tag == "plurals":
            for item in el:
                entries[(name, item.attrib["quantity"])] = native_text(item.text or "")
    raw_dir = bundle_dir / "raw"
    if raw_dir.exists():
        for raw_file in sorted(raw_dir.glob("*.txt")):
            entries[(raw_file.stem, "other")] = raw_file.read_text(encoding="utf-8")
    return entries


def check_protected_slots(root: Path) -> list[str]:
    failures: list[str] = []
    phone_entries = load_xml_bundle(root / "i18n/generated/android/android-phone")
    wear_entries = load_xml_bundle(root / "i18n/generated/android/android-wear")
    ftl_text = (root / "i18n/catalog/source/en-US.ftl").read_text(encoding="utf-8")
    for meta_path in sorted((root / "i18n/catalog/meta").glob("*.json")):
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        msg_id = meta_path.stem
        slots = meta.get("protected_slots") or []
        # Check context 'keep <domain> verbatim' requirements even when protected_slots is empty.
        ctx = meta.get("context", "")
        for m in re.finditer(r"keep\s+([a-z0-9.-]+\.[a-z]{2,}(?:/[^\s.,;)]*)?)\s+verbatim", ctx, re.IGNORECASE):
            domain = m.group(1)
            if (
                f"{msg_id}:{domain}" not in KNOWN_CONTEXT_VERBATIM_DEBT
                and not any(domain in (s.get("value") or "") for s in slots)
            ):
                failures.append(f"{msg_id}: context requires keeping {domain!r} verbatim but protected_slots omits it")
        if not slots:
            continue
        key = "m" + msg_id.encode("utf-8").hex()
        bundles = meta.get("bundles") or []
        risk = meta.get("risk", "routine")
        enum_values = (meta.get("selector") or {}).get("enum_values") or []
        lookup_keys = [f"{key}_v{v.encode('utf-8').hex()}" for v in enum_values] if enum_values else [key]
        templates: list[str] = []
        for bundle in bundles:
            table = phone_entries if bundle == "android-phone" else wear_entries
            for lk in lookup_keys:
                for (ek, _qty), text in table.items():
                    if ek == lk:
                        templates.append(text)
        if not templates:
            failures.append(f"{msg_id}: no compiled template found for protected_slots check")
            continue
        for slot in slots:
            val = slot.get("value", "")
            kind = slot.get("kind", "")
            name = slot.get("name", "")
            if not val:
                continue
            if not any(val in t for t in templates):
                failures.append(f"{msg_id}: protected slot '{name}' ({kind}) value {val!r} missing from compiled template")
            if risk != "legal":
                for t in templates:
                    if val in t:
                        pseudo = pseudo_localize_template(t)
                        if kind == "url" and val not in pseudo:
                            failures.append(f"{msg_id}: url protected slot {val!r} mutated by pseudo-localization")
            # Flag any accepted-input slot that freezes lowercase English UI prose instead of a URL/brand/token.
            if (
                kind == "accepted-input"
                and re.fullmatch(r"[a-z][a-z '’-]+", val)
                and val not in ("solstone", "sol pbc", "vit", "https", "http", "tls")
                and f"{msg_id}:{name}" not in KNOWN_PROTECTED_SLOT_DEBT
            ):
                failures.append(f"{msg_id}: protected slot '{name}' freezes translatable UI heading {val!r}")
    # Sanity check FTL has no stray unbalanced pseudo delimiters
    if "⟦" in ftl_text or "⟧" in ftl_text:
        failures.append("en-US.ftl already contains pseudo-locale bracket delimiters")
    return failures


def build_staged_catalog(root: Path, out_tsv: Path) -> dict[str, int]:
    pin = json.loads((root / "i18n/compiler.json").read_text(encoding="utf-8"))
    if pin.get("channel") != "production":
        raise SystemExit(f"Expected production compiler pin, got {pin.get('channel')!r}")
    phone_entries = load_xml_bundle(root / "i18n/generated/android/android-phone")
    wear_entries = load_xml_bundle(root / "i18n/generated/android/android-wear")
    messages_json = json.loads((root / "i18n/messages.json").read_text(encoding="utf-8"))
    wear_id_by_key = {"m" + msg_id.encode("utf-8").hex(): msg_id for msg_id in messages_json}

    risk_by_key: dict[str, str] = {}
    id_by_key: dict[str, str] = {}
    for meta_path in sorted((root / "i18n/catalog/meta").glob("*.json")):
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        msg_id = meta_path.stem
        base_key = "m" + msg_id.encode("utf-8").hex()
        risk = meta.get("risk", "routine")
        enum_values = (meta.get("selector") or {}).get("enum_values") or []
        keys = [f"{base_key}_v{v.encode('utf-8').hex()}" for v in enum_values] if enum_values else [base_key]
        for k in keys:
            risk_by_key[k] = risk
            id_by_key[k] = msg_id

    lines: list[str] = []
    phone_keys = set()
    for (k, qty), text in sorted(phone_entries.items()):
        if k not in risk_by_key:
            continue
        risk = risk_by_key[k]
        pseudo = pseudo_localize_template(text, legal_verbatim=(risk == "legal"))
        b64 = base64.b64encode(pseudo.encode("utf-8")).decode("ascii")
        lines.append(f"android-phone\t{k}\t{qty}\t{risk}\t{id_by_key[k]}\t{b64}")
        phone_keys.add(id_by_key[k])

    wear_keys = set()
    for (k, qty), text in sorted(wear_entries.items()):
        if k not in wear_id_by_key:
            continue
        msg_id = wear_id_by_key[k]
        risk = risk_by_key.get(k, "routine")
        pseudo = pseudo_localize_template(text, legal_verbatim=(risk == "legal"))
        b64 = base64.b64encode(pseudo.encode("utf-8")).decode("ascii")
        lines.append(f"android-wear\t{k}\t{qty}\t{risk}\t{msg_id}\t{b64}")
        wear_keys.add(msg_id)

    out_tsv.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return {
        "phone_ids": len(phone_keys),
        "wear_ids": len(wear_keys),
        "rows": len(lines),
    }


def build_phone_meta_tsv(root: Path, out_tsv: Path) -> int:
    """Emit phone catalog metadata so JVM tests drive public phoneText() without internal APIs."""
    lines: list[str] = []
    for meta_path in sorted((root / "i18n/catalog/meta").glob("*.json")):
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        bundles = meta.get("bundles") or []
        if "android-phone" not in bundles:
            continue
        msg_id = meta_path.stem
        sel = meta.get("selector") or {}
        sel_type = sel.get("type", "")
        sel_name = sel.get("name", "")
        default_variant = sel.get("enum_default", "")
        variants = ",".join(sel.get("enum_values") or [])
        args = ",".join(f"{a['name']}:{a['type']}" for a in (meta.get("arguments") or []))
        lines.append(f"{msg_id}\t{sel_type}\t{sel_name}\t{default_variant}\t{variants}\t{args}")
    out_tsv.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return len(lines)


def self_test(root: Path) -> int:
    sample = "last seen %1$s on solstone"
    wrapped = pseudo_localize_template(sample)
    assert wrapped == "⟦láást séééén ⟧%1$s⟦ óón solstone⟧", f"unexpected wrap: {wrapped!r}"
    filled = wrapped.replace("%1$s", "FixtureArgAlpha")
    assert "FixtureArgAlpha" in strip_bracketed(filled), "arg token swallowed inside brackets"
    assert not unallowlisted_runs(filled), f"unexpected runs: {unallowlisted_runs(filled)}"
    leaked = wrapped.replace("%1$s", "execution")
    assert "execution" in unallowlisted_runs(leaked), "raw wire token escaped unallowlisted check"
    overlap = ALLOWED_EXACT & FORBIDDEN_IN_ALLOWLIST
    assert not overlap, f"forbidden words entered ALLOWED_EXACT: {sorted(overlap)}"
    for bad in ("status", "unavailable", "running", "pause", "resume", "cancel", "settings", "ok", "on", "off", "unknown", "connected", "waiting", "syncing", "journal", "watch", "phone", "error"):
        assert bad in unallowlisted_runs(f"⟦óók ⟧{bad}"), f"common UI word {bad!r} must be flagged"
    assert unallowlisted_runs("⟦unbalanced") == ["<unbalanced-brackets>"]
    with tempfile.TemporaryDirectory(prefix="solstone-pseudo-self-") as tmp:
        counts = build_staged_catalog(root, Path(tmp) / "pseudo.tsv")
        meta_count = build_phone_meta_tsv(root, Path(tmp) / "phone-meta.tsv")
    assert counts["phone_ids"] >= MIN_PHONE_KEYS, counts
    assert counts["wear_ids"] >= MIN_WEAR_KEYS, counts
    assert meta_count == counts["phone_ids"], f"meta_count={meta_count} != phone_ids={counts['phone_ids']}"
    prot = check_protected_slots(root)
    print(f"pseudo-locale self-test ok: phone_ids={counts['phone_ids']} wear_ids={counts['wear_ids']} rows={counts['rows']} meta_rows={meta_count} protected_slot_findings={len(prot)}")
    for item in prot:
        print(f"  protected-slot-finding: {item}")
    return 0


def run_gradle(staged_tsv: Path, meta_tsv: Path, report_dir: Path) -> int:
    gradle = "./gradlew"
    cmd = [
        gradle,
        "--no-daemon" if os.environ.get("SOLSTONE_PSEUDO_NO_DAEMON") == "1" else "--parallel",
        "-Dsolstone.pseudoLocale=1",
        f"-Dsolstone.pseudoCatalog={staged_tsv}",
        f"-Dsolstone.pseudoMeta={meta_tsv}",
        f"-Dsolstone.pseudoReportDir={report_dir}",
        ":formfactor:phone:testDebugUnitTest",
        "--tests",
        "app.solstone.observer.formfactor.phone.PhonePseudoLocaleTest",
        ":apps:phone:testMockDebugUnitTest",
        "--tests",
        "app.solstone.observer.phone.PhoneAppPseudoLocaleTest",
        ":apps:wear:testDebugUnitTest",
        "--tests",
        "app.solstone.observer.wear.WearPseudoLocaleTest",
    ]
    res = subprocess.run(cmd, cwd=ROOT)
    return res.returncode


def aggregate_reports(report_dir: Path, expected_counts: dict[str, int], prot_failures: list[str], strict: bool) -> tuple[int, dict]:
    modules_seen: set[str] = set()
    missing_scenarios: list[str] = []
    bad_canaries: list[str] = []
    violations: list[dict] = []
    scenario_count = 0
    phone_checked = 0
    wear_checked = 0

    for report_file in sorted(report_dir.glob("*.json")):
        data = json.loads(report_file.read_text(encoding="utf-8"))
        mod = data["module"]
        modules_seen.add(mod)
        seen_scenarios = set(data.get("scenarios", []))
        scenario_count += len(seen_scenarios)
        for req in REQUIRED_SCENARIOS.get(mod, []):
            if req not in seen_scenarios:
                missing_scenarios.append(f"{mod}:{req}")
        bad_canaries.extend(f"{mod}:{c}" for c in data.get("bad_canaries", []))
        phone_checked = max(phone_checked, int(data.get("phone_ids_checked", 0)))
        wear_checked = max(wear_checked, int(data.get("wear_ids_checked", 0)))
        for v in data.get("violations", []):
            if strict:
                # Re-check outside-bracket tokens with the central surgical allowlist.
                text = v.get("rendered", "")
                runs = unallowlisted_runs(text) if v.get("kind") == "unbracketed" else [v.get("detail", "")]
                if runs:
                    violations.append({**v, "module": mod, "runs": runs})
            else:
                violations.append({**v, "module": mod})

    for mod in REQUIRED_SCENARIOS:
        if mod not in modules_seen:
            missing_scenarios.append(f"{mod}:<module-missing>")

    if phone_checked < expected_counts["phone_ids"]:
        bad_canaries.append(f"phone_ids_checked={phone_checked}<expected={expected_counts['phone_ids']}")
    if wear_checked < expected_counts["wear_ids"]:
        bad_canaries.append(f"wear_ids_checked={wear_checked}<expected={expected_counts['wear_ids']}")

    summary = {
        "modules": sorted(modules_seen),
        "phone_ids_checked": phone_checked,
        "wear_ids_checked": wear_checked,
        "scenarios": scenario_count,
        "missing_scenarios": missing_scenarios,
        "bad_canaries": bad_canaries,
        "protected_slot_failures": prot_failures,
        "violations": violations,
    }
    print(
        f"pseudo-locale: modules={len(modules_seen)} phone_ids={phone_checked}/{expected_counts['phone_ids']} "
        f"wear_ids={wear_checked}/{expected_counts['wear_ids']} scenarios={scenario_count} "
        f"missing_scenarios={len(missing_scenarios)} bad_canaries={len(bad_canaries)} "
        f"protected_slot_failures={len(prot_failures)} violations={len(violations)}"
    )
    for item in missing_scenarios:
        print(f"  MISSING: {item}")
    for item in bad_canaries:
        print(f"  CANARY: {item}")
    for item in prot_failures:
        print(f"  PROTECTED_SLOT: {item}")
    for v in violations:
        print(f"  VIOLATION [{v.get('module')}] {v.get('scenario')} ({v.get('kind')}): {v.get('detail')} | rendered={v.get('rendered')!r}")

    failed = bool(missing_scenarios or bad_canaries or prot_failures or violations)
    return (1 if (strict and failed) else 0), summary


def main() -> int:
    parser = argparse.ArgumentParser(description="Run pre-interpolation en-XA pseudo-locale gate.")
    parser.add_argument("--self-test", action="store_true", help="Run offline Python checks without Gradle.")
    parser.add_argument("--strict", action="store_true", help="Exit non-zero on any finding.")
    parser.add_argument("--json-out", type=Path, help="Optional path for summary JSON.")
    parser.add_argument("--keep-stage", action="store_true", help="Retain temp directory for debugging.")
    args = parser.parse_args()

    if args.self_test:
        return self_test(ROOT)

    # Confirm committed catalog lock is intact before staging.
    lock_rc = subprocess.run([sys.executable, str(ROOT / "scripts/i18n.py"), "--check"], cwd=ROOT).returncode
    if lock_rc != 0:
        return lock_rc

    tmp_dir = Path(tempfile.mkdtemp(prefix="solstone-android-pseudo-"))
    try:
        staged_tsv = tmp_dir / "pseudo-catalog.tsv"
        meta_tsv = tmp_dir / "phone-meta.tsv"
        report_dir = tmp_dir / "reports"
        report_dir.mkdir(parents=True, exist_ok=True)
        counts = build_staged_catalog(ROOT, staged_tsv)
        build_phone_meta_tsv(ROOT, meta_tsv)
        prot_failures = check_protected_slots(ROOT)
        gradle_rc = run_gradle(staged_tsv, meta_tsv, report_dir)
        agg_rc, summary = aggregate_reports(report_dir, counts, prot_failures, strict=args.strict)
        if args.json_out:
            args.json_out.parent.mkdir(parents=True, exist_ok=True)
            args.json_out.write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        if gradle_rc != 0:
            print(f"pseudo-locale: Gradle test run exited {gradle_rc}", file=sys.stderr)
            return gradle_rc
        return agg_rc
    finally:
        if args.keep_stage:
            print(f"pseudo-locale: retained stage at {tmp_dir}")
        else:
            shutil.rmtree(tmp_dir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
