//! 重启退避（CORE-005）：有界指数退避，绝不无限快速重启。
use core_journal::restart::{RestartController, RestartPolicy};

#[test]
fn delay_grows_exponentially_and_is_capped() {
    let policy = RestartPolicy::new(250, 30_000, 8, 60_000).expect("valid policy");
    assert_eq!(policy.delay_for(0), 250);
    assert_eq!(policy.delay_for(1), 500);
    assert_eq!(policy.delay_for(2), 1_000);
    assert_eq!(policy.delay_for(6), 16_000);
    // 上限封顶：不能让延迟无界增长
    assert_eq!(policy.delay_for(7), 30_000);
    assert_eq!(policy.delay_for(30), 30_000);
    // 极大 attempt 也不能 panic 或回绕成小值
    assert_eq!(policy.delay_for(u32::MAX), 30_000);
}

#[test]
fn policy_rejects_inconsistent_bounds() {
    assert!(
        RestartPolicy::new(1_000, 500, 8, 60_000).is_err(),
        "max < base 必须被拒"
    );
    assert!(
        RestartPolicy::new(250, 30_000, 0, 60_000).is_err(),
        "max_attempts 至少为 1"
    );
    assert!(
        RestartPolicy::new(250, 250, 1, 0).is_ok(),
        "相等与零稳定期合法"
    );
}

#[test]
fn controller_backs_off_then_gives_up() {
    let policy = RestartPolicy::new(250, 30_000, 3, 60_000).expect("policy");
    let mut controller = RestartController::new(policy);

    let first = controller.record_crash(1_000, "crash");
    assert!(!first.give_up);
    assert_eq!(first.delay_ms, 250);
    assert_eq!(controller.attempts(), 1);

    let second = controller.record_crash(2_000, "crash");
    assert_eq!(second.delay_ms, 500);
    assert_eq!(controller.attempts(), 2);

    let third = controller.record_crash(3_000, "crash");
    assert_eq!(third.delay_ms, 1_000);
    assert_eq!(controller.attempts(), 3);

    // 到上限：立刻放弃，且不产生一个「还要再等」的假延迟。
    let fourth = controller.record_crash(4_000, "crash");
    assert!(fourth.give_up);
    assert_eq!(fourth.delay_ms, 0, "放弃时不应再要求等待");
    assert_eq!(fourth.attempt, 3, "放弃时不推进尝试次数");
    assert_eq!(controller.history().len(), 4);
}

#[test]
fn stable_runtime_resets_the_backoff() {
    let policy = RestartPolicy::new(250, 30_000, 2, 60_000).expect("policy");
    let mut controller = RestartController::new(policy);
    controller.mark_started(0);
    controller.record_crash(1_000, "crash");
    controller.record_crash(2_000, "crash");
    assert!(
        controller.record_crash(3_000, "crash").give_up,
        "连续崩溃应放弃"
    );

    // 撑过稳定期之后再崩：视为新问题，从 base 重新退避。
    controller.mark_started(100_000);
    let after_stable = controller.record_crash(161_000, "crash");
    assert!(!after_stable.give_up, "稳定运行后不应直接放弃");
    assert_eq!(after_stable.delay_ms, 250);
    assert_eq!(controller.attempts(), 1);
}

#[test]
fn reset_clears_state() {
    let policy = RestartPolicy::new(250, 30_000, 2, 60_000).expect("policy");
    let mut controller = RestartController::new(policy);
    controller.mark_started(0);
    controller.record_crash(1_000, "crash");
    controller.record_crash(2_000, "crash");
    assert_eq!(controller.attempts(), 2);

    controller.reset();
    assert_eq!(controller.attempts(), 0);
    // reset 之后重新从 base 开始，且不会因为「上次启动时间很旧」而误判稳定期。
    let decision = controller.record_crash(10_000, "crash");
    assert!(!decision.give_up);
    assert_eq!(decision.delay_ms, 250);
}

#[test]
fn history_records_each_decision() {
    let policy = RestartPolicy::new(250, 30_000, 1, 60_000).expect("policy");
    let mut controller = RestartController::new(policy);
    controller.record_crash(1_000, "oom");
    controller.record_crash(2_000, "oom");
    let history = controller.history();
    assert_eq!(history.len(), 2);
    assert_eq!(history[0]["reason"], serde_json::json!("oom"));
    assert_eq!(history[0]["giveUp"], serde_json::json!(false));
    assert_eq!(history[0]["delayMs"], serde_json::json!(250));
    assert_eq!(history[1]["giveUp"], serde_json::json!(true));
    // at 必须是 ISO-8601，便于与日志对齐。
    assert!(history[0]["at"]
        .as_str()
        .map(|at| at.starts_with("1970-01-01T"))
        .unwrap_or(false));
}
