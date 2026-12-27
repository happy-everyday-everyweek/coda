# Android 定时任务派发

CronCreate 以工具上下文的 sessionId（缺省取端口归属会话）为创建与绑定校验的同一来源；没有归属会话时保持未绑定。

```text
Android SQLite 到期 revision → CAS 认领（租约、dispatchId、会话） → CLI v4/command sendText
    ↑ 到期回收保留 dispatchId 与会话                         ↓ 仅 proto.sessionNotFound
    └──────── 原 commandId 重放 ←── 原工作区 session/resume 一次 ┘
```

调度器不订阅、不切换前台会话，不抢占当前轮。CLI CommandInbox 独占命令准入与持久化事实；accepted 或已接受的 duplicate 才能结算。失去 ACK 时重放同一 sessionId + commandId；拒绝、失败或恢复失败走原退避。未绑定的任务先持久化本轮创建的会话，下一轮仍新建。旧版无所有者的孤儿认领可回收；用户修改使旧快照失效。桌面通道和协议字段不变。

## 丢失 ACK、暂停与终态

```text
SQLite 认领 → sendText 超时 → 同一命令退避重试（最多三次发送）
    暂停或耗尽次数 + 未知结果 → 原会话、原命令 v4/commands/query（只查，不恢复或重发）
                                   ├─ 已接受 → 原认领结算一次；已暂停不排下轮，单次任务完成
                                   ├─ 明确失败 → 释放命令，允许编辑
                                   └─ 未知、查询不可用 → 保留键，退避再查
```

确认尚未发送的暂停认领直接释放。暂停且仍待对账时禁止启用或改写输入、计划；结算后达上限的任务不能直接重新启用。查账与派发共用所有者和版本保护，旧回调不能结算第二次。不新增表列或协议字段。

CLI 收到 `TurnSteerDiscarded(user_removed)` 时，持久化取消已完成；Gateway 解除 live pin 时必须让 CommandInbox 缓存 `failed/fault.command.inputCancelled` 而不是旧的 accepted。重启前后，原键的查询与重放均应返回该失败；正常 drain 和 promoted 不算取消。
