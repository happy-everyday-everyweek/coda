//! 时间工具：只做 ISO-8601 UTC 的产出与换算。
//!
//! 自实现是 ADR-0006 的要求（零运行时依赖，不为一个时间戳引入 chrono）。
//! 格式必须与 Node `new Date(ms).toISOString()` 逐字一致——锁文件与快照
//! 都是两个实现共读的，差一个字符就会被对方当成无效值。
use std::time::{SystemTime, UNIX_EPOCH};

/// ISO-8601 UTC（毫秒 + `Z`），与 Node `new Date().toISOString()` 同格式。
///
/// 锁文件是两个实现共读的，`startedAt` 若写成别的格式，Node 侧解析不出来
/// 就当成无效记录——所以这里必须真的产出 ISO，而不是「近似」。
/// 当前 Unix 毫秒。注入时钟的场景（测试）请直接用调用方给的值。
pub fn now_unix_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

pub fn now_iso() -> String {
    let duration = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default();
    iso_from_unix_ms(duration.as_millis() as u64)
}

pub fn iso_from_unix_ms(unix_ms: u64) -> String {
    let secs = (unix_ms / 1000) as i64;
    let millis = unix_ms % 1000;
    let days = secs.div_euclid(86_400);
    let seconds_of_day = secs.rem_euclid(86_400);
    let (year, month, day) = civil_from_days(days);
    let hour = seconds_of_day / 3600;
    let minute = (seconds_of_day % 3600) / 60;
    let second = seconds_of_day % 60;
    format!("{year:04}-{month:02}-{day:02}T{hour:02}:{minute:02}:{second:02}.{millis:03}Z")
}

/// Howard Hinnant 的 civil_from_days：把「1970-01-01 起的天数」还原成公历年月日。
/// 自己实现是因为 ADR-0006 只允许零运行时依赖，为一个时间戳引入 chrono 不划算。
fn civil_from_days(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

#[cfg(test)]
mod tests {
    use super::iso_from_unix_ms;

    #[test]
    fn iso_matches_known_instants() {
        // 与 Node `new Date(ms).toISOString()` 的已知输出逐字比对。
        assert_eq!(iso_from_unix_ms(0), "1970-01-01T00:00:00.000Z");
        assert_eq!(
            iso_from_unix_ms(1_700_000_000_000),
            "2023-11-14T22:13:20.000Z"
        );
        // 闰日与年末，容易写错的边界。
        assert_eq!(
            iso_from_unix_ms(1_709_164_800_000),
            "2024-02-29T00:00:00.000Z"
        );
        assert_eq!(
            iso_from_unix_ms(1_735_689_599_999),
            "2024-12-31T23:59:59.999Z"
        );
    }
}
