//! Parser lokálních synchronizovaných textů `.lrc`.
//!
//! Podporuje `[mm:ss]`, `[mm:ss.xx]`, `[mm:ss.xxx]`, více časů na řádku, `[offset:±ms]`;
//! metadata (`[ar:…]`, `[ti:…]` …) a slovní značky `<mm:ss.xx>` ignoruje. Řádky bez času
//! se zahodí. Výsledek je seřazený podle času. Žádné hledání textů na internetu.

use serde_json::{json, Value};

#[derive(Debug, Clone, PartialEq)]
pub struct Line {
    pub time_ms: i64,
    pub text: String,
}

/// Rozparsuje `mm:ss(.frac)` na milisekundy.
fn parse_time(s: &str) -> Option<i64> {
    let (m, rest) = s.split_once(':')?;
    let minutes: i64 = m.trim().parse().ok()?;
    let (sec, frac) = match rest.split_once(['.', ':']) {
        Some((a, b)) => (a, b),
        None => (rest, ""),
    };
    let seconds: i64 = sec.trim().parse().ok()?;
    if !(0..60).contains(&seconds) || minutes < 0 {
        return None;
    }
    let frac_ms = if frac.is_empty() {
        0
    } else {
        let digits: String = frac.chars().take_while(|c| c.is_ascii_digit()).take(3).collect();
        if digits.is_empty() {
            return None;
        }
        let v: i64 = digits.parse().ok()?;
        match digits.len() {
            1 => v * 100,
            2 => v * 10,
            _ => v,
        }
    };
    Some(minutes * 60_000 + seconds * 1000 + frac_ms)
}

fn strip_word_tags(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(start) = rest.find('<') {
        match rest[start..].find('>') {
            Some(end) if parse_time(&rest[start + 1..start + end]).is_some() => {
                out.push_str(&rest[..start]);
                rest = &rest[start + end + 1..];
            }
            _ => {
                out.push_str(&rest[..=start]);
                rest = &rest[start + 1..];
            }
        }
    }
    out.push_str(rest);
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

pub fn parse(text: &str) -> Vec<Line> {
    let mut offset = 0i64;
    let mut lines = Vec::new();
    for raw in text.lines() {
        let mut rest = raw.trim_start_matches('\u{feff}').trim();
        let mut times = Vec::new();
        while rest.starts_with('[') {
            let Some(end) = rest.find(']') else { break };
            let tag = &rest[1..end];
            if let Some(t) = parse_time(tag) {
                times.push(t);
            } else if let Some(v) = tag.strip_prefix("offset:") {
                offset = v.trim().parse().unwrap_or(0);
            }
            rest = rest[end + 1..].trim_start();
        }
        if times.is_empty() {
            continue;
        }
        let text = strip_word_tags(rest);
        for t in times {
            lines.push(Line { time_ms: t, text: text.clone() });
        }
    }
    // Kladný offset = text dřív (konvence formátu LRC).
    for l in &mut lines {
        l.time_ms = (l.time_ms - offset).max(0);
    }
    lines.sort_by_key(|l| l.time_ms);
    lines
}

pub fn parse_json(text: &str) -> Value {
    Value::Array(parse(text).into_iter().map(|l| json!({"t": l.time_ms, "text": l.text})).collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_common_forms() {
        let lrc = "\u{feff}[ar:Někdo]\n[ti:Píseň]\n[00:12.50]První řádek\n[00:05]Úvod\n[01:02.123][00:30.00]Refrén\nbez času\n[00:40.00]<00:40.00>Slovo <00:41.00>za <00:42.00>slovem\n[xx:yy]rozbité\n";
        let l = parse(lrc);
        let t: Vec<i64> = l.iter().map(|x| x.time_ms).collect();
        assert_eq!(t, vec![5000, 12_500, 30_000, 40_000, 62_123]);
        assert_eq!(l[1].text, "První řádek");
        assert_eq!(l[2].text, "Refrén");
        assert_eq!(l[3].text, "Slovo za slovem");
    }

    #[test]
    fn offset_shifts_lines() {
        let l = parse("[offset:+500]\n[00:10.00]a\n[00:00.20]b");
        assert_eq!(l[0].time_ms, 0);
        assert_eq!(l[1].time_ms, 9500);
    }

    #[test]
    fn garbage_does_not_panic() {
        assert!(parse("[[[]]]\n[:]\n[99999999999999999999:00]x\n<<>>").is_empty());
    }
}
