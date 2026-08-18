# iOS X-M5 Catalog A/B Experiment Design

日期：2026-08-18

## 目标

区分 X-M5 首次 `9053 -> D620 -> D621` 返回 1815 个 handle 的根因：

1. 相机的 SearchMode 保留了 RAW 筛选状态；或
2. handle 列表包含 JPG/HEIF，但当前 iOS 没有及时读取和合并 ObjectInfo。

本实验不改变 X-T5 的默认路径，不把所有 XApp 初始化命令复制到首屏，也不修改下载协议。

## 实验变量

同一台 X-M5、同一固件、同一手机、同一张卡、一次只改变一个 wire-visible 变量：

- A：当前 iOS 路径，首次 `9053` 前不写 SearchMode。
- B：首次 `9053` 前写一次空 SearchMode（`9051`），随后执行同样的 `9053 -> D620 -> D621`。

两组都记录 SearchMode 读取/写入结果；如果 B 改变 handle 数量或前 20 个对象的格式分布，才进入下一阶段设计。

## 诊断数据

每次 Catalog 记录：

- SearchMode 当前值和 reset 响应；
- `D620` 数量、`D621` handle 数量、日期组数量；
- 前 20 个 handle 的标准 `1008 ObjectInfo`：formatCode、filename、captureDate、compressedSize；
- JPG、HEIF、RAW、Video、Unknown 的计数；
- `GalleryReady` 时 authoritative ObjectInfo 数量。

ObjectInfo 诊断失败不能改变 Catalog membership，也不能把 Unknown 标记成 RAW。

## 成功标准

- A/B 结果可明确判断 SearchMode 是否影响 1815 个 handle；
- 日志能证明前 20 个 handle 的真实格式，而不是 UI fallback；
- X-T5 既有连接和 Catalog 流程不发生行为变化；
- 未经证据确认前，不将 B 直接设为所有机型的生产默认值。

## 后续决策

- 若 B 恢复 JPG/HEIF 或显著扩大 handle 集合：设计 session 级 SearchMode 能力探测和 reset。
- 若 A/B handle 集合不变但 ObjectInfo 显示 JPG/HEIF：实现后台 metadata store 和增量 Catalog merge。
- 若 A/B 都只有 RAW：继续验证 D604 HEIF/RAW 扩展能力和 X-M5 的 PTP ObjectInfo format code，再决定扩展查询。
