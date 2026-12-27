# Android 定时任务派发

CronCreate 以工具上下文的 sessionId（缺省取端口归属会话）为创建与绑定校验的同一来源；没有归属会话时保持未绑定。

```text
Android SQLite 到期 revision → CAS 认领（租约、dispatchId、会话） → CLI v4/command sendText
    ↑ 到期回收保留 dispatchId 与会话                         ↓ 仅 proto.sessionNotFound
    └──────── 原 commandId 重放 ←── 原工作区 session/resume 一次 ┘
```

调度器不订阅、不切换前台会话，不抢占当前轮。CLI CommandInbox 独占命令准入与持久化事实；accepted 或已接受的 duplicate 才能结算。失去 ACK 时重放同一 sessionId + commandId；拒绝、失败或恢复失败走原退避。未绑定的任务先持久化本轮创建的会话，下一轮仍新建。旧版无所有者的孤儿认领可回收；用户修改使旧快照失效。桌面通道和协议字段不变。
