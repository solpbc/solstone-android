// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

use solstone_notice_presentation::{Arrival, Disposition, Effect, Fact, Revision, decide};

/// Integer codes for one presentation fact.
///
/// Revision: absent 0, older 1, same 2, newer 3.
/// Arrival: live 0, catch-up 1, repeat 2, sealed 3.
/// Disposition: none -1, event 0, active 1, resolved 2, withdrawn 3.
/// Bools are 0 or 1. Any other code returns -1.
///
/// The result packs effect in bits 0–2 (ignore 0, reset 1, clear 2, inline 3,
/// local 4, sealed 5), accept in bit 3, and remember in bit 4.
#[unsafe(no_mangle)]
pub extern "C" fn solstone_notice_decide(
    scope_changed: i32,
    same_scope: i32,
    revision: i32,
    arrival: i32,
    disposition: i32,
    alert: i32,
    read: i32,
    explicit_unread: i32,
    settled: i32,
    outstanding: i32,
    permission: i32,
    preference: i32,
    foreground: i32,
) -> i32 {
    let fact = match fact_from_codes(Codes {
        scope_changed,
        same_scope,
        revision,
        arrival,
        disposition,
        alert,
        read,
        explicit_unread,
        settled,
        outstanding,
        permission,
        preference,
        foreground,
    }) {
        Some(fact) => fact,
        None => return -1,
    };
    pack(decide(fact))
}

struct Codes {
    scope_changed: i32,
    same_scope: i32,
    revision: i32,
    arrival: i32,
    disposition: i32,
    alert: i32,
    read: i32,
    explicit_unread: i32,
    settled: i32,
    outstanding: i32,
    permission: i32,
    preference: i32,
    foreground: i32,
}

fn bit(value: i32) -> Option<bool> {
    match value {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn fact_from_codes(codes: Codes) -> Option<Fact> {
    Some(Fact {
        scope_changed: bit(codes.scope_changed)?,
        same_scope: bit(codes.same_scope)?,
        revision: match codes.revision {
            0 => Revision::Absent,
            1 => Revision::Older,
            2 => Revision::Same,
            3 => Revision::Newer,
            _ => return None,
        },
        arrival: match codes.arrival {
            0 => Arrival::Live,
            1 => Arrival::CatchUp,
            2 => Arrival::Repeat,
            3 => Arrival::Sealed,
            _ => return None,
        },
        disposition: match codes.disposition {
            -1 => None,
            0 => Some(Disposition::Event),
            1 => Some(Disposition::Active),
            2 => Some(Disposition::Resolved),
            3 => Some(Disposition::Withdrawn),
            _ => return None,
        },
        alert: bit(codes.alert)?,
        read: bit(codes.read)?,
        explicit_unread: bit(codes.explicit_unread)?,
        settled: bit(codes.settled)?,
        outstanding: bit(codes.outstanding)?,
        permission: bit(codes.permission)?,
        preference: bit(codes.preference)?,
        foreground: bit(codes.foreground)?,
    })
}

fn pack(decision: solstone_notice_presentation::Decision) -> i32 {
    let effect = match decision.effect {
        Effect::Ignore => 0,
        Effect::Reset => 1,
        Effect::Clear => 2,
        Effect::Inline => 3,
        Effect::Local => 4,
        Effect::Sealed => 5,
    };
    effect | i32::from(decision.accept) << 3 | i32::from(decision.remember) << 4
}

#[cfg(test)]
mod tests {
    use super::solstone_notice_decide;
    use std::fs;
    use std::path::PathBuf;

    #[test]
    fn live_background_export_is_28() {
        assert_eq!(
            solstone_notice_decide(0, 1, 3, 0, 0, 1, 0, 0, 0, 0, 1, 1, 0),
            28
        );
    }

    #[test]
    fn unknown_code_is_minus_one() {
        assert_eq!(
            solstone_notice_decide(2, 1, 3, 0, 0, 1, 0, 0, 0, 0, 1, 1, 0),
            -1
        );
        assert_eq!(
            solstone_notice_decide(0, 1, 9, 0, 0, 1, 0, 0, 0, 0, 1, 1, 0),
            -1
        );
        assert_eq!(
            solstone_notice_decide(0, 1, 3, 0, 4, 1, 0, 0, 0, 0, 1, 1, 0),
            -1
        );
    }

    #[test]
    fn export_matches_every_vector_row() {
        let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../vendor/solstone-notice-presentation/vectors/presentation.tsv");
        let text = fs::read_to_string(&path).unwrap();
        let mut rows = text
            .lines()
            .filter(|line| !line.is_empty() && !line.starts_with('#'));
        let header = rows.next().unwrap();
        assert_eq!(
            header,
            "case scope_changed same_scope revision arrival disposition alert read explicit_unread settled outstanding permission preference foreground effect accept remember"
        );
        let mut saw_live = false;
        for line in rows {
            let column: Vec<&str> = line.split_whitespace().collect();
            assert_eq!(column.len(), 17, "{line}");
            let packed = solstone_notice_decide(
                code(column[1]),
                code(column[2]),
                revision(column[3]),
                arrival(column[4]),
                disposition(column[5]),
                code(column[6]),
                code(column[7]),
                code(column[8]),
                code(column[9]),
                code(column[10]),
                code(column[11]),
                code(column[12]),
                code(column[13]),
            );
            let expected = expected_pack(column[14], column[15], column[16]);
            assert_eq!(packed, expected, "{}", column[0]);
            if column[0] == "live_background" {
                assert_eq!(packed, 28);
                saw_live = true;
            }
        }
        assert!(saw_live);
    }

    fn code(token: &str) -> i32 {
        match token {
            "0" => 0,
            "1" => 1,
            other => panic!("unknown bit {other}"),
        }
    }

    fn revision(token: &str) -> i32 {
        match token {
            "absent" => 0,
            "older" => 1,
            "same" => 2,
            "newer" => 3,
            other => panic!("unknown revision {other}"),
        }
    }

    fn arrival(token: &str) -> i32 {
        match token {
            "live" => 0,
            "catch_up" => 1,
            "repeat" => 2,
            "sealed" => 3,
            other => panic!("unknown arrival {other}"),
        }
    }

    fn disposition(token: &str) -> i32 {
        match token {
            "none" => -1,
            "event" => 0,
            "active" => 1,
            "resolved" => 2,
            "withdrawn" => 3,
            other => panic!("unknown disposition {other}"),
        }
    }

    fn expected_pack(effect: &str, accept: &str, remember: &str) -> i32 {
        let effect = match effect {
            "ignore" => 0,
            "reset" => 1,
            "clear" => 2,
            "inline" => 3,
            "local" => 4,
            "sealed" => 5,
            other => panic!("unknown effect {other}"),
        };
        let accept = code(accept);
        let remember = code(remember);
        effect | accept << 3 | remember << 4
    }
}
