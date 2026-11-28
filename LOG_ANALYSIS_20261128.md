# WMS 日志分析报告（2026-11-28）

> 日志：`~/workspace/user/files/wms-ws_073045_37_9k6x.log`，651 行，2026-11-28 19:21–19:24，两个会话。
> 会话 1（19:21:52）：登录后只逛到 SNL01LOCLKUP；会话 2（19:23:15 起）是完整作业流，本报告以会话 2 为主。
> 保密：登录 EXEC 含密码、登录响应含会话令牌，本报告一律写「[密码已脱敏]」「[令牌已脱敏]」，不贴原文值。

## 0. 总纲：这是一个通用引擎，不是 44 个特例

用户定性：**每一个项目内容和操作都差不多，原理都一样，都是拉取端口的数据过来、按照数据提交，本来就是一个很简易的 WAP 网页。**

实测结论与这一定性完全一致。整个系统只有一条通用管线：

```
拉屏定义（META01 → OT,03）→ 按定义渲染字段 → 按 SEND 提交 EXEC → 按响应类型号跳转下一屏
```

- **变的只有每屏的数据**：屏名、标题、字段名、标签、过程名、尾部指令组合。
- **不变的是引擎**：取数格式、渲染规则、提交拼法、跳转语义，全屏同一套。
- 因此重做的正确做法是：**写一个通用引擎 + 让所有屏走同一条路，不要给每个屏写特例**。屏定义就是配置。
- 本报告 §1–§5 按引擎的四个环节写（拉取 / 渲染 / 提交 / 跳转），§6 列“变的 vs 不变的”，§7–§9 是屏清单、EXEC 参数表、时间线，§10 是与原生版的差异表，§11 是重做清单，§12 是确实特殊的屏（特例清单）。

---

## 1. 拉取：通用格式

### 1.1 传输层（全会话一致）

- WS：`wss://wms.pantum.com:443/wm_webrf`；服务器是 jWebSocket（welcome 报文自报 `org.jwebsocket.plugins.system` v1.0 RC1）；连上先收 `maxframesize40000000`。
- 保活：客户端发 `<id> PING` → 服务器回 `<id> PONG` → 客户端回裸 `pda`（无编号）。
- 确认：每条服务器响应都带一个 7 位 `server_msg_id`（如 `9762773`），客户端收到后立即回 `pda<server_msg_id>`；服务器不收到确认会停发。
- 请求编号：每条 OUT 都有一个 6 位 `req_id`（如 `024778`、`049390`），**前导 0 要保留**（是字符串不是数字）；每次请求新生成，与会话无关。
- 编码：整段响应先整段 URL decode 一次再切分；注意双重编码（`%2520`→空格、`%253D`→`=`、`%250C`→字面 `%0C`）。
  - blob 分隔符 `\x0c` 有两种形态：单编码（`%0C`→一次 decode 即真字节，OT,03 屏定义）与双编码（`%250C`→一次 decode 后是字面 `%0C`，OT,01 结果 blob）。解析时取先出现的 `\x0c` 或 `%0C` 作为 blob 起点；blob 内含字面逗号，**绝不能按逗号切**——只切头部 9 个字段，其余整段当 blob。

### 1.2 启动序列（每次登录固定一套）

```
EXEC NSPRFMETAOT08（登录）→ OT,01（令牌+仓库）
EXEC NSPRFCG01 → OT,01（10 字段，[9]='[]'）
EXEC NSPRFMETA02 → OT,03（翻译，见 1.4）
EXEC nspdrfallmsg → OT,01
EXEC NSPRFMETA03 → OT,03（翻译）
EXEC NSPRFMETA01（LL1）→ OT,03（屏定义）
EXEC NSPRFLL1 → OT,01 → META01 SND00 → EXEC NSPRFSND00 → META01 M1 → EXEC NSPRFM1 → OT,05 → META01 EQID → META01 EQID01 → EXEC NSPRFEQID01 → OT,05 → META01 M2（主菜单）
```

### 1.3 META01 取屏定义（核心拉取）

- 请求：`EXEC NSPRFMETA01  1,<用户>,<随机6位>,<仓库>,INFOR,META,01,wms.pantum.com:443,<屏名>,NSD,16x20,zh,`（注意：语言是 `zh`，不是 `zh_CN`；见 §10 差异 11）。
- 响应：OT,03，头部 9 字段后跟 blob。blob 以 `\x0c` 分隔记录，记录分两类：
  - **字段记录**（42 项，backtick `` ` `` 分隔）：`[0]`名、`[1]`类型、`[2]`方向、`[3]`序号、`[4]`屏名、`[5]`命名空间、`[6]`标题、`[7]`过程、`[8]`标签、`[11]`lookup 屏、`[13]`默认值、`[23]`可编辑、`[24]`必填、`[25]`可见、`[26]`强制大写、`[27]`掩码、`[34]`vtype。不足 42 项的按空处理。
  - **尾部指令记录**（6 项）：`[0]`序号、`[1]`指令文本、`[2]`指令类型、`[3]`目标屏。见 §4.5。
- 字段记录判定：`[1]` 是 0–5 的数字且 `[2]` 是 HEADER / SEND / RECEIVE / DISPLAY 之一；其余皆为指令。

### 1.4 META02 / META03 翻译（启动时各取一次，原生引擎不需要）

- 响应也是 OT,03，blob 记录形如 `` code~DEFAULT:Accept~`display_value~接受~` ``（`\x0c` 分隔，`~` 分隔键值），即 UI 字符串的中英对照表。
- 屏定义本身已带中文标签，所以原生引擎**不需要** META02/META03 即可渲染；原生版没取它们是对的，不用补。

### 1.5 登录（唯一特殊的拉取）

- 请求：`EXEC NSPRFMETAOT08  1,<用户>,<随机6位>,,INFOR,OT,08,wms.pantum.com:443,en,[密码已脱敏],WEBRF,INFOR,`——注意三点特殊：①仓库字段为空；② locale 是 `en`（不是 URL 里的 `zh_CN`，也不是 META01 的 `zh`）；③这是全日志唯一在过程名后用**两个空格**的 EXEC（其余均为一个空格；服务器应是不敏感的）。
- 响应：OT,01，22 个字段 + blob；数据首值是会话令牌 [令牌已脱敏]，blob 里带仓库 `INFOR_WM_wmwhse2` 及其显示名。
- 重连：`EXEC NSPRFWEBRFOT08`，业务参数为 `(en, "", WEBRF, INFOR, <令牌>)`，不用密码（原生版已有此逻辑，本日志未出现重连实例）。

---

## 2. 渲染：通用规则

### 2.1 字段结构（全屏同一套 42 项）

| 下标 | 含义 | 备注 |
|---|---|---|
| [0] | 字段名 | 提交时的键 |
| [1] | 类型 | 0=label，1=input，2=choice；本日志无 3/4/5 |
| [2] | 方向 | HEADER / SEND / RECEIVE / DISPLAY |
| [3] | 序号 | 显示/提交顺序（有坑，见 2.4） |
| [4] | 屏名 | |
| [6] | 标题 | 屏标题 |
| [7] | 过程 | HEADER 记录带提交过程名 |
| [8] | 标签 | 屏上显示的中文标签 |
| [11] | lookup 屏 | 非空 = 该字段可按 F2 打开查找屏 |
| [13] | 默认值 | 见 2.3 |
| [23] | 可编辑 | `1`=可编辑 |
| [24] | 必填 | `1`=必填（全日志仅 19 个） |
| [25] | 可见 | `0`=隐藏（全日志 127 个），隐藏字段仍参与提交 |
| [26] | 强制大写 | `true`=强制大写（281 个，扫码/输入类字段几乎全是） |
| [27] | 掩码 | `?` 的个数 ≈ 最大输入长度（如库位 10 个 `?`、序列号 18 个 `?`） |
| [34] | vtype | 校验类型（本日志未见实际约束作用） |

### 2.2 方向决定一切（渲染 + 提交的分水岭）

53 次 META01 共 863 条字段记录：HEADER 51 / RECEIVE 483 / DISPLAY 50 / SEND 279。

- **SEND**：要提交的字段。屏上一般是输入框（type=1）或隐藏固定值；提交时只拼这些（§3）。
- **RECEIVE**：服务器回填的字段。屏上只显示，不提交；OT,01/OT,02 的数据按顺序填到这里（§4.2）。
- **DISPLAY**：纯展示字段（计算值、固定文本），不提交。
- **HEADER**：每屏一条，带屏标题 [6] 与提交过程名 [7]；HEADER 的 [13] 是屏标题文本（如 `Labor  Login    LL1`）。
- 类型分布：type=0（label）653 个、type=1（input）204 个、type=2（choice）6 个。渲染器只需实现 0/1/2 三种。

### 2.3 默认值 [13]（117 个非空，分三类）

1. **菜单项标签**：菜单屏的 SEND 字段值即显示文本（如 IM2 的 `RC=Receiving`、`PM1=Picking`；M2 的 `PTPALPUT01` 等 14 项）。
2. **固定值**：`EQID01.startwork='N'`、`LL1.logout` 的 DISPLAY 值为 `YES`、`STDPK11.flag='LOC'`、`STDPK12-1.flag='PUTAWAYZONE'`——提交时原样带上。
3. **HEADER 标题文本**：如 `WMS Main Menu   M2`。

### 2.4 序号 [3] 的坑（渲染顺序 ≠ 提交顺序的唯一例外）

多数屏的 SEND 序号是连续 1..N，但有四类例外，**排序必须用“按序号稳定排序”（同序号保持定义原顺序）**，不能假设连续、不能按序号数值算下标：

- STDPKFTH：SEND 序号 `22, 22, 30, 31`（taskgroup 与 orderkey 都是 22，顺序依赖定义原顺序；实测 EXEC 顺序为 taskgroup、orderkey、dropid、lastloc，与稳定排序一致）。
- STDPK2F2：SEND 序号 `1, 3, 4, 5, 10`（不连续，但排序后与实测 EXEC 一致）。
- STDPKESC / STDPKESCX：SEND 序号 `23–29`（大序号，与 STDPK21 的字段位置对应）。
- RTXRECHECK1-X：唯一 SEND 字段序号是 `2`（不是 1）。

### 2.5 值跨屏携带（同名即继承）

- 框架行为：切屏时，同名字段的值自动带到下一屏（SETSCREEN / SETSENDIF 的 `SEND,SEND` 即此语义）。实测证据：STDPK11 的 `loc` 值原样出现在 STDPK11X、STDPK12X-1 的 EXEC 里；STDPK11 的 `flag='LOC'` 原样出现在 STDPK11X-1 的 EXEC 里（STDPK12-1 的 `flag='PUTAWAYZONE'` 同理）；STDPKFTH 的 `taskgroup` 原样出现在 STDPK21、STDPK2F2、STDPKESCX 的 EXEC 里。
- 原生版的 `fieldValues`（按名保存 + 渲染时 `fieldValues[name] ?: field.value`）已实现此语义，是对的，不要改。

### 2.6 菜单屏（一种特殊的渲染）

- 尾部只有 `MENU` 一条指令；SEND 字段即菜单项，字段名=目标屏名，值=显示标签。
- 本日志的菜单屏：M2（14 项）、IM2（15 项）、IQ（8 项）、RTXPICK（3 项）、RTXCONSOLIDATION（7 项）、RTXMOVE（7 项）、PM1（8 项）。
- 点菜单项 = 取该屏的 META01（定义已缓存则直接渲染，不再取）。

---

## 3. 提交：通用规则

### 3.1 EXEC 的固定形状（全屏一致，零例外）

```
<req_id> EXEC <过程名>  <参数串>
参数串 = 8 字段头 + SEND 字段值（按序号排序）+ 尾空字段
```

- **8 字段头**（逐位固定）：`[1, 用户, 随机6位, 仓库, INFOR, 过程前缀, 过程末2位, host]`。
  - 过程拆分规则：`[5]` = 过程名去掉 `NSPRF` 前缀后再去掉末 2 字符；`[6]` = 过程名末 2 字符。如 `STDPK11X` → `[5]=STDPK1`、`[6]=1X`；`STDPK11X-1` → `[5]=STDPK11X`、`[6]=-1`；`METAOT08` → `[5]=OT`、`[6]=08`；`nspdrfallmsg` → `[5]=nspdrfallm`、`[6]=sg`。
  - 例外只有登录：仓库字段为空（其余 EXEC 均为 `INFOR_WM_wmwhse2`）。
- **SEND 字段值**：按 §2.4 的序号稳定排序，每个值 `encodeURIComponent`，逗号连接。**只拼 SEND 字段**——RECEIVE / DISPLAY / HEADER 一律不提交。
  - 已逐屏验证（§8）：STDPK11X（4 项）、STDPK12X-1（5 项）、STDPK2F2（5 项）、STDPKESCX（6 项）、PTPALPUT02X（14 项）、SNL01 三个 lookup（各 3 项）。REBUILD_PLAN 的嫌疑 #1（“框架发全量字段”）**不成立**，原生版的 SEND-only 是对的。
- **尾空字段**：参数串末尾恒有一个空字段（即行尾逗号）。全屏一致，包括 0 个 SEND 字段的 M1（参数串以 `host,` 结尾）。原生版 `buildExecParams`（SEND 值各跟一个逗号）与之一致。
- 空值占位：SEND 字段值为空时占一个空位（连续逗号），不省略、不移位。顺序与空值占位全屏一致。

### 3.2 过程名来源

- 优先取 HEADER 记录 [7]（如 `NSPRFSTDPK11X`、`NSPRFPTPALPUT01X`）。
- HEADER [7] 为空的屏分两类：
  - NOXMIT / MENU 屏（STDPK11、STDPK12-1、STDPK21、PTPALPUT01/02、M2/IM2 等）：本身不发 EXEC，过程名用不上。
  - SEARCHRESULT 屏（STDPK11-1、SNL01S）：用户选行后要提交，但 HEADER [7] 为空；原生版用 `"NSPRF"+屏名+"X"` 推导（如 `NSPRFSTDPK11-1X`），**未经实测**（本日志里 STDPK11-1 没有 EXEC，框架直接进了 STDPK11X）。见 §10 差异 9。
- 注意：`ACCESSORYREVIEW01` 的 HEADER 过程是 `ACCESSORYREVIEW01X`（无 `NSPRF` 前缀）——并非所有过程都以 NSPRF 开头，不要硬编码前缀假设。

### 3.3 提交屏的两类

- **XMITONLY 屏**：只发 EXEC（如 STDPK11X、STDPK12X-1、STDPKFTH、STDPK2F2、PTPALPUT01X/02X、SNL01 三个 lookup、RTXRECHECK1-X）。
- **NOXMIT 屏**：不发 EXEC，只按尾部指令跳转（如 STDPK11、STDPK12-1、STDPK21、STDPKESC、PTPALPUT01/02、RTXRECHECK1/2）。NOXMIT 屏的“提交”动作实际是走到下一屏（SENDIF 目标或查找屏）。

---

## 4. 响应与跳转：通用规则

### 4.1 响应头（全类型一致，9 字段）

`[1, 用户, 会话, 仓库, OT/RF, 类型, host, 结果, 计数]`，之后是数据或 blob。

- `[7]` 结果为 `No Error` 即成功；否则为错误文本。
- `[8]` 计数 = 数据行数（OT,01/OT,02）或记录数（OT,03 屏定义时一般为 1；OT,03 count 0 = 空定义，见 4.4）。

### 4.2 核心规则：响应类型号 = rectype，IFRECEIVE 按它选下一屏

这是本日志验证得最干净的一条通用规则。屏尾部的 `IFRECEIVE(<目标屏>,1,(EXPRI(RECEIVE->rectype,N,=)))`，其中的 `N` 就是响应类型号：

| 响应类型 | rectype | 实测去向（证据） |
|---|---|---|
| OT,00 | 0 | SNL01 三个 lookup → SNL01S（结果屏） |
| OT,01 | 1 | STDPK11X → STDPK12-1；STDPK2F2 → STDPKFTH；PTPALPUT01X → PTPALPUT02；STDPKFTH → STDPK21；STDPK11X-1（LOC）→ STDPK11-1 |
| OT,02 | 2 | STDPK12X-1 → STDPKFTH |
| OT,05 | 5 | M1 → EQID |
| OT,03 | — | 屏定义（不是数据，见 1.3） |
| RF,09 | — | 错误（见 4.3） |

- 多个 IFRECEIVE 时按定义顺序取第一个匹配的；`SETIFRECEIVE / SETRETIFRECEIVE` 规定数据往下一屏的哪个方向搬（SEND / RECEIVE / DISPLAY）。
- **反例即证据**：STDPK12X-1 的 OT,02 若按“类型号”误读会走错；原生版把它当普通 OT,01 处理（见 §10 差异 2）。

### 4.3 OT,01 / OT,02 数据 → RECEIVE 字段的映射规则

- 头后数据（`[9]` 起）按**顺序**填入该屏 RECEIVE 方向、序号 ≥10 的字段；前 9 个 RECEIVE 字段（ptcid、userid、taskid、compid、appflag、rectype、server、miscmsg、rectotal，序号 1–9）对应 9 字段响应头，不取数据。
- **必须按顺序映射，不能按序号数值算下标**：STDPKFTH 的 `lotattr` 序号 32、`lot` 序号 33，但响应只有 23 个字段（数据 14 个），顺序映射才对。
- 验证实例：
  - STDPKFTH OT,01（14 个数据）：taskgroup=`G0000252643`、ordertype=`费用性领料-null`、zarbp=`()`、storerkey=`PANTUM`、sku=`201141000701`、skudescr=物料描述、loc=`101A1903-1`、showloc=`101A1903-1(6180)`、locqty=`5`、qty=`2.0`、showqty=`2.0`、toloc=`PICKTO/null`、lotattr=`60126180-|-`、lot=`0000222214`。
  - PTPALPUT01X OT,01（12 个数据）：id=``、palletKey=`TP36318715`、lpnType=`PALLET`、idCount=`28-81ZG`、storerKey=`PANTUM`、sku=`301211000701`、skuDisplay=`301211000701 (12)`、skuDescr=物料描述、qty=``、toLoc=`81ZG0101-1`、outType=``、notes=``。
  - STDPK12X-1 OT,02（3 个数据）：dropid=``、lastloc=``、taskgroup=`G0000252643`。
  - RTXRECHECK1-X OT,01（1 个数据）：printer=`P2`。
- OT,01 多行 blob：`\x0c` 分隔行，行内逗号分隔、首列为空；查找屏用通用 `Value1–7 / Desc1–7` 接收（如 STDPK11X-1 的 LOC 返回 5 行区组：`101A,101B,…,101G,区`）。
- OT,00（lookup 结果）：与 OT,01 同形，blob 行是逗号分隔的列表（如 SNL01IDLKUP 返回 7 个序列号 + 库位列）。**OT,00 与 OT,01 只有类型号不同，解析方式完全相同。**
- OT,05：菜单类确认，无数据（如 M1、EQID01 的 EXEC 响应）；只用于 rectype 路由，不渲染数据。

### 4.4 OT,03 空定义 = 流程结束

- STDPKESCX 提交后服务器回 `OT,03 count 0`、空定义（无 blob）。这是“本流程结束”的信号。
- 实测随后用户回到菜单并选了 RTXCONSOLIDATION（M2 定义已缓存，故无 META01 M2，只有 META01 RTXCONSOLIDATION）。原生版对此的处理是 Toast“完成”+ 回上一屏（见 §10 差异 7）。

### 4.5 尾部指令语义（各屏同一套）

| 指令 | 语义（全屏一致） |
|---|---|
| NOXMIT | 本屏不发 EXEC；只按 SENDIF / SETSCREEN 跳转 |
| XMITONLY | 本屏只发 EXEC；响应后按 IFRECEIVE 跳转 |
| SENDIF(目标,1,(TRUE)) | 无条件去目标屏（NOXMIT 屏的主跳转） |
| SENDIF(目标,1,(条件)) | 条件成立去目标屏；本日志出现过 OR 条件：`SENDIF(M2,1,(EXPRI(RECEIVE->rectype,1,=)) \| (EXPRI(RECEIVE->rectype,5,=)))`（EQID 屏） |
| SETSENDIF / SETRETSENDIF | 把 SENDIF 的目标与值搬运方向定下来（配合 SETSCREEN 用） |
| SETSCREEN(目标,SEND,SEND) | 去目标屏（一般是查找屏），同名字段值带过去 |
| IFRECEIVE(目标,1,(EXPRI(RECEIVE->rectype,N,=))) | 响应类型号 = N 时去目标屏（§4.2） |
| SETIFRECEIVE / SETRETIFRECEIVE(目标,方向,方向) | 数据搬运方向：把本屏 RECEIVE 的值按方向搬到目标屏 |
| SETRETSCREEN | 与 SETRETIFRECEIVE 同类，定返回屏 |
| AUTOENTER | 自动提交（无需用户按确认） |
| KEYSTROKE(F2,屏,1) | 按 F2 去该屏（查找） |
| KEYSTROKE(F4,屏,1) | 按 F4 去该屏 |
| CANCEL(屏,1,(TRUE)) | 取消去该屏（一般是原因屏，如 STDPKESC） |
| ERROR(n,屏,1) / SETERROR | **出错时**去该屏；不是“有数据就去”（见 §10 差异 2） |
| ERRORYESNO | 出错时弹窗确认（Yes/No），去指定屏 |
| LOOKUPSCREEN | 本屏是查找屏（-1 / -X 后缀屏） |
| SEARCHRESULT | 本屏是结果选择屏（STDPK11-1、SNL01S），SEND 字段只有一个 `selector` |
| MENU | 本屏是菜单屏 |
| EXITONERROR | 出错即退出到 ERROR 屏 |
| EXITONKEY | 按键即退出 |
| CALCFIELDPOS(2,-2) | 界面布局提示（光标/字段位置计算），与业务无关 |

### 4.6 查找屏的返回规则（LOOKUPSCREEN / -1 / -X 屏）

查找屏 EXEC 后分两支（实测）：

- **返回了数据行 → 显示结果选择屏**：SNL01IDLKUP/SKULKUP → SNL01S；STDPK11X-1（LOC，5 行区组）→ STDPK11-1。
- **校验通过（无待选列表）→ 回到调用者的下一屏**：STDPK11X-1（PUTAWAYZONE，2 行任务号，含当前任务 `G0000252643`）→ 直接进 STDPK12X-1（即调用者 STDPK12-1 的 SENDIF(TRUE) 目标），未显示 STDPK11-1。
- LOC 与 PUTAWAYZONE 的差异点：LOC 返回的是**区组列表**（`101A,101B,…,区`，需用户选区）；PUTAWAYZONE 返回的是**任务号列表**（含当前任务，属校验通过）。精确的“何时显示选择器、何时直接放行”判定条件，本日志只有这一对样本，**未完全确定**，列为待验证项（§11 第 5 条）。重做时应对该分支加日志，拿更多样本再定。

### 4.7 错误响应 RF,09

- 形如 `[%s,%s,%s,%s,RF,09,%s,输入内容错误,%s]`（`%s` 为占位符，`[7]` 为错误文本）。
- 本日志唯一实例：PTPALPUT01X 托盘号输错（`CY4KV003KE`）→ RF,09「输入内容错误」→ 框架回 PTPALPUT01（ERROR 指令目标）让用户重输；随后正确托盘 `CW5PV004R7` → OT,01 成功 → PTPALPUT02。
- 原生版把 RF,09 当普通错误只弹提示、不跳转（见 §10 差异 2 的一部分）。

---

## 5. 渲染补充：字段类型与只读/隐藏如何体现

- **只读**：`editable [23] = 0` 的 SEND 字段不可编辑（149 个 `editable=1` 可编辑、133 个 `=0` 只读，其余 581 条是 RECEIVE/DISPLAY/HEADER，无此标志）。只读 SEND 字段的值来自默认值 [13] 或上游屏带过来的值，提交时照常拼进去（如 `flag`）。
- **隐藏**：`visible [25] = 0` 的字段不显示（127 个），但只要方向是 SEND 就参与提交（如 `STDPK11.flag`、`STDPK12-1.flag`、`STDPKESCX` 的部分字段）。隐藏 ≠ 不提交。
- **必填**：`required [24] = 1` 仅 19 个字段；原生版提交前按 SEND 字段的 required 做客户端校验，与框架一致（服务器也会再校验）。
- **强制大写**：`upper [26] = true` 共 281 个字段，输入/扫码后转大写。
- **最大长度**：掩码 [27] 的 `?` 个数即最大输入长度（`startwork` 只有 1 个 `?`，值为 `N`；库位 10 个；序列号 18 个）。
- **choice（type=2）**：全日志仅 6 个字段是 choice，未见其选项数据的拉取方式（可能在屏定义内或 META02 翻译里），重做时如遇 choice 屏需另抓样本。

---

## 6. 变的 vs 不变的

### 6.1 不变的（引擎，写一次，全屏复用）

| 环节 | 不变内容 |
|---|---|
| 传输 | WS 地址与 jWebSocket 握手；PING/PONG + 裸 `pda`；每响应回 `pda<server_msg_id>`；req_id 6 位、前导 0 |
| 拉取 | META01 取屏定义（OT,03，`\x0c` + backtick）；启动序列固定；META02/03 翻译格式（`~` 键值） |
| 渲染 | 字段 42 项结构；方向四分法（HEADER/SEND/RECEIVE/DISPLAY）；类型 0/1/2；[23]/[24]/[25]/[26]/[27] 标志语义；值按名跨屏携带 |
| 提交 | 8 字段头 + 过程拆分规则；SEND-only；按序号稳定排序；URL 编码；尾空逗号；空值占位 |
| 响应 | 9 字段头；类型号 = rectype；OT,01/OT,02 数据顺序映射到 RECEIVE（序号 ≥10）；OT,00 与 OT,01 同形；RF,09 错误格式；OT,03 空定义 = 结束 |
| 跳转 | NOXMIT / XMITONLY / SENDIF / SETSCREEN / IFRECEIVE / KEYSTROKE / CANCEL / ERROR / MENU / LOOKUPSCREEN / SEARCHRESULT 的语义，全屏同一套 |

### 6.2 变的（每屏的数据，定义即配置）

| 维度 | 例子 |
|---|---|
| 屏名 / 标题 | STDPK11「STD Pick标准拣货」、SNL01「序列号查询」、PTPALPUT01「托盘上架->输入托/箱」 |
| 字段名 / 标签 / 类型 / 顺序 | STDPK11 有 loc/taskgroup/wavekey/orderkey/sku/flag；SNL01 有 sku/id/loc；PTPALPUT02X 有 14 个 SEND 字段 |
| 过程名 | NSPRFSTDPK11X、NSPRFSTDPK12X-1、NSPRFSNL01IDLKUP……（HEADER [7] 给出） |
| 尾部指令组合 | STDPK11 是 NOXMIT+SENDIF+SETSCREEN；STDPK11X 是 XMITONLY+IFRECEIVE+ERROR；SNL01 是 SETSCREEN×3 + IFRECEIVE |
| SEND 字段集合 | 0 个（M1）到 18 个（STDPK21）不等 |

### 6.3 结论

重做原生版 = **实现 §1–§5 的通用引擎**，屏定义全部走 META01 现取现解析；不要给 STDPK、SNL01、PTPALPUT 各写一套提交/跳转逻辑。唯一需要按屏 hardcode 的是极少数固定入口（登录、主菜单 M2），其余一律由定义驱动。

---

## 7. 屏清单（44 个唯一屏，53 次 META01）

| 屏名 | 标题 | HEADER 过程 | SEND 数 | 尾部关键指令 |
|---|---|---|---|---|
| LL1 | 人工登录 | NSPRFLL1 | 1 | ERRORYESNO；XMITONLY |
| SND00 | 序列号通知 (Xmit) | NSPRFSND00 | 1 | ERRORYESNO；XMITONLY |
| M1 | 检查人工 (Xmit) | NSPRFM1 | 0 | IFRECEIVE(EQID,rectype=5)；IFRECEIVE(EQIDLB,rectype=4)；XMITONLY |
| EQID | 在关闭“人工”模块状态下输入设备 ID | — | 5 | NOXMIT；SENDIF(EQID01,TRUE)；SENDIF(M2,rectype=1或5) |
| EQID01 | 在关闭“人工”模块状态下输入设备 ID (Xmit) | NSPRFEQID01 | 3 | IFRECEIVE(EQID,rectype=9)；IFRECEIVE(EMQ1,rectype=1)；XMITONLY |
| M2 | 客制化菜单 | — | 14 | MENU |
| IM2 | 主要菜单 | — | 15 | MENU |
| IQ | 库存余额菜单 | — | 8 | MENU |
| SNL01 | 序列号查询 | NSPRFSNL01 | 3 | IFRECEIVE(SNL01A,rectype=0)；SETSCREEN×3（IDLKUP/SKULKUP/LOCLKUP） |
| SNL01LOCLKUP | 序列库位查找 | NSPRFSNL01LOCLKUP | 3 | XMITONLY；IFRECEIVE(SNL01S,rectype=0)；LOOKUPSCREEN |
| SNL01IDLKUP | 序列 LPN 查找 | NSPRFSNL01IDLKUP | 3 | XMITONLY；IFRECEIVE(SNL01S,rectype=0)；LOOKUPSCREEN |
| SNL01S | 序列号查询结果 | — | 1 | SEARCHRESULT |
| SNL01SKULKUP | 序列 SKU 查找 | NSPRFSNL01SKULKUP | 3 | XMITONLY；IFRECEIVE(SNL01S,rectype=0)；LOOKUPSCREEN |
| IQ04 | 按箱查询库存 | NSPRFIQ04 | 1 | ERROR(1,IQ05,1)；AUTOENTER |
| RTXPICK | 标准拣货 | — | 3 | MENU |
| STDPK11 | STD Pick标准拣货 | — | 6 | NOXMIT；SENDIF(STDPK11X,TRUE)；AUTOENTER；SETSCREEN(STDPK11X-1) |
| STDPK11X-1 | （空标题） | — | 2 | LOOKUPSCREEN；IFRECEIVE(STDPK11-1,rectype=1)；XMITONLY |
| STDPK11-1 | STD Pick标准拣货 | — | 1 | SEARCHRESULT |
| STDPK11X | STD Pick标准拣货 | NSPRFSTDPK11X | 4 | XMITONLY；IFRECEIVE(STDPK12-1,rectype=1)；ERROR(9,STDPK11,1) |
| STDPK12-1 | STD Pick标准拣货 | — | 6 | NOXMIT；SENDIF(STDPK12X-1,TRUE)；AUTOENTER；SETSCREEN(STDPK11X-1) |
| STDPK12X-1 | STD Pick标准拣货 | NSPRFSTDPK12X-1 | 5 | XMITONLY；IFRECEIVE(STDPK12,rectype=1)；IFRECEIVE(STDPKFTH,rectype=2)；ERROR(9,STDPK12-1,1) |
| STDPKFTH | STD Pick标准拣货 | NSPRFSTDPKFTH | 4 | XMITONLY；IFRECEIVE(STDPK21,rectype=1)；IFRECEIVE(STDPK11,rectype=3)；ERROR(9,STDPK11,1) |
| STDPK21 | STD Pick标准拣货 | — | 18 | NOXMIT；SENDIF(STDPK21X,TRUE)；KEYSTROKE(F2,STDPK2F2)；CANCEL(STDPKESC)；KEYSTROKE(F4,STDPK2F4) |
| STDPK2F2 | STD Pick标准拣货 | NSPRFSTDPK2F2 | 5 | XMITONLY；IFRECEIVE(STDPKFTH,rectype=1) |
| STDPKESC | 原因 | — | 6 | NOXMIT；SENDIF(STDPKESCX,TRUE)；CANCEL(STDPKESC)；AUTOENTER |
| STDPKESCX | 原因 | NSPRFSTDPKESCX | 6 | XMITONLY；IFRECEIVE(STDPK11,rectype=3)；IFRECEIVE(STDPKFTH,rectype=1)；IFRECEIVE(STDPK21,rectype=2)；ERROR(9,STDPKESC,1) |
| RTXCONSOLIDATION | RTX:RTXCONSOLIDATION_Desc | — | 7 | MENU |
| RTXRECHECK1 | 复核 | — | 8 | NOXMIT；SENDIF(RTXRECHECK1-X,TRUE)；AUTOENTER |
| RTXRECHECK1-X | （空标题） | — | 1 | XMITONLY；IFRECEIVE(RTXRECHECK2,rectype=1)；ERROR(9,RTXRECHECK1,1) |
| RTXRECHECK2 | 复核 | — | 8 | NOXMIT；SENDIF(RTXRECHECK2-X,TRUE)；AUTOENTER |
| ACCESSORYREVIEW01 | 配件复核01 | ACCESSORYREVIEW01X | 1 | AUTOENTER；CANCEL(RTXCONSOLIDATION)；IFRECEIVE(ACCESSORYREVIEW01CHOOSETYPE,rectype=1) |
| PTPALPUT01 | 托盘上架->输入托/箱 | — | 14 | NOXMIT；SENDIF(PTPALPUT01X,TRUE)；AUTOENTER |
| PTPALPUT01X | 托盘上架->输入托/箱 | NSPRFPTPALPUT01X | 1 | XMITONLY；EXITONERROR；ERROR(9,PTPALPUT01,1)；IFRECEIVE(PTPALPUT02,rectype=1) |
| PTPALPUT02 | 托盘上架->输入至库位 | — | 14 | NOXMIT；SENDIF(PTPALPUT02X,TRUE)；AUTOENTER |
| PTPALPUT02X | 托盘上架->输入至库位 | NSPRFPTPALPUT02X | 14 | XMITONLY；EXITONERROR；ERROR(9,PTPALPUT02,1) |
| RTXMOVE | 移动 | — | 7 | MENU |
| RTXLPB01 | 托盘库位移动->输入库位 | — | 5 | NOXMIT；AUTOENTER；SENDIF(RTXLPB02,TRUE) |
| PBT2 | 托盘箱绑定->输入托盘 | — | 1 | NOXMIT；AUTOENTER；SENDIF(PBT21,TRUE) |
| RTXHRB01 | 托盘箱解绑->输入托盘 | — | 2 | NOXMIT；AUTOENTER；SENDIF(RTXHRB0101,TRUE) |
| PTTSP01 | 托盘箱绑定->输入托盘 | — | 1 | NOXMIT；AUTOENTER；SENDIF(PTTSP01X,TRUE) |
| RTXLYBRACKETREMOVAL11 | 不合格拆托一(选项和输入原托盘) | — | 3 | NOXMIT；AUTOENTER；SENDIF(RTXLYBRACKETREMOVAL11X,TRUE)；CANCEL(RTXMOVE) |
| ONESTAGELPNMOVE01 | 箱移动 | — | 5 | NOXMIT；AUTOENTER；SENDIF(ONESTAGELPNMOVE01X,TRUE) |
| PM1 | 拣货菜单 | — | 8 | MENU |
| IQ10 | 订单 ID 查找 | NSPRFIQ10 | 2 | ERROR(1,IQ14)；AUTOENTER |

注：STDPK11X-1 与 RTXRECHECK1-X 的 HEADER 标题为空（定义里无标题记录），属正常现象。

---

## 8. 业务 EXEC 参数表（逐位，解码后）

通用头（8 位，`[1..8]`）：`[1, 用户, 随机6位, 仓库, INFOR, 过程前缀, 过程末2位, wms.pantum.com:443]`。下表只列业务参数（`[8]` 起）+ 尾空；`[8]` 起的编号与 EXEC 参数串中的实际位置一致。`∅` = 空值占位。

### 8.1 启动 / 登录类

| 过程 | 业务参数（逐位） | 响应 |
|---|---|---|
| NSPRFMETAOT08（登录） | `[8]=en`、`[9]=[密码已脱敏]`、`[10]=WEBRF`、`[11]=INFOR`、`[12]=∅`（尾空） | OT,01：22 字段 + blob（首值=令牌 [令牌已脱敏]，blob 含仓库 `INFOR_WM_wmwhse2`） |
| NSPRFCG01 | 全空（仅头 + 尾空） | OT,01：10 字段，`[9]='[]'` |
| NSPRFMETA02 | `[8]=∅` | OT,03 翻译 blob |
| nspdrfallmsg | 全空 | OT,01 |
| NSPRFMETA03 | `[8]=∅` | OT,03 翻译 blob |
| NSPRFMETA01 | `[8]=屏名`、`[9]=NSD`、`[10]=16x20`、`[11]=zh`、`[12]=∅` | OT,03 屏定义 |
| NSPRFLL1 | `[8]=∅`、`[9]=∅`（1 个 SEND logout=`∅` + 尾空） | OT,01：14 字段，`[13]='wms.pantum.com:56544'` |
| NSPRFSND00 | `[8]=∅`、`[9]=∅`（SEND userid=`∅` + 尾空） | OT,01：14 字段 |
| NSPRFM1 | `[8]=∅`（0 个 SEND，仅尾空） | OT,05（无数据） |
| NSPRFEQID01 | `[8]=∅`（eqid）、`[9]=N`（startwork）、`[10]=∅`（owner）、`[11]=∅` | OT,05（无数据） |

### 8.2 序列号查询 SNL01（三个 lookup，SEND 均为 sku / id / loc）

| 过程 | 业务参数（逐位） | 响应 |
|---|---|---|
| NSPRFSNL01IDLKUP | `[8]=序列号`（sku 字段，可空）、`[9]=∅`（id）、`[10]=库位`（loc）、`[11]=∅` | OT,00，blob 行：序列号 + 库位列（如 `CY5PV0003P,…,103A0118-1`） |
| NSPRFSNL01SKULKUP | `[8]=∅`、`[9]=∅`、`[10]=库位`、`[11]=∅` | OT,00 |
| NSPRFSNL01LOCLKUP | 同上（3 个 SEND + 尾空） | OT,00 |

实测实例：IDLKUP `[8]=∅,[10]=103A0118-1`（只输库位）；`[8]=301000116101,[10]=103A0118-1`（序列号+库位）；SKULKUP `[8]=∅,[9]=∅,[10]=103A0117-1`。注意：序列号填在 **sku** 字段（`[8]`），不是 id 字段（`[9]` 恒空）。

### 8.3 标准拣货 STDPK

| 过程 | 业务参数（逐位，SEND 顺序） | 响应 |
|---|---|---|
| NSPRFSTDPK11X-1（LOC 校验） | `[8]=库位`（loc）、`[9]=LOC`（flag）、`[10]=∅` | OT,01：计数 5 + blob（5 行区组） |
| NSPRFSTDPK11X-1（PUTAWAYZONE 校验） | `[8]=库位`、`[9]=PUTAWAYZONE`、`[10]=∅` | OT,01：计数 2 + blob（2 行任务号，含当前任务） |
| NSPRFSTDPK11X | `[8]=库位`（loc）、`[9]=∅`（wavekey）、`[10]=∅`（orderkey）、`[11]=∅`（sku）、`[12]=∅` | OT,01：计数 0（纯确认） |
| NSPRFSTDPK12X-1 | `[8]=库位`、`[9]=∅`、`[10]=∅`、`[11]=∅`、`[12]=任务单号`（taskgroup）、`[13]=∅` | OT,02：`[11]=任务单号` |
| NSPRFSTDPKFTH | `[8]=任务单号`（taskgroup）、`[9]=∅`（orderkey）、`[10]=∅`（dropid）、`[11]=∅`（lastloc）、`[12]=∅` | OT,01：23 字段（任务明细，见 §4.3） |
| NSPRFSTDPK2F2 | `[8]=任务单号`（taskgroup）、`[9]=PANTUM`（storerkey）、`[10]=序列号`（sku）、`[11]=库位`（loc）、`[12]=60126180-|-`（lotattr）、`[13]=∅` | OT,01：计数 0（纯确认） |
| NSPRFSTDPKESCX | `[8]=任务单号`、`[9]=PANTUM`、`[10]=序列号`、`[11]=EXIT`（reason）、`[12]=库位`、`[13]=60126180-|-`（lotattr）、`[14]=∅` | OT,03：计数 0 空定义（流程结束） |

实测实例（STDPK2F2，10 次循环，序列号/库位轮换）：`201141000701/101A1903-1`、`201121100001/101A2204-1`、`201141000601/101A2214-1`、`201141000501/101E0507-1`、`201141000801/103A2006-1`，各出现两次；lotattr 恒为 `60126180-|-`。

### 8.4 托盘上架 PTPALPUT

| 过程 | 业务参数（逐位） | 响应 |
|---|---|---|
| NSPRFPTPALPUT01X | `[8]=托盘号`（lpn）、`[9]=∅` | OT,01：21 字段（托盘明细，见 §4.3）；托盘号输错时为 RF,09「输入内容错误」 |
| NSPRFPTPALPUT02X | `[8]=CW5PV004R7`（lpn）、`[9]=28-81ZG`（idCount）、`[10]=301211000701 (12)`（skuDisplay）、`[11]=O1-BP2302W-国内-I-220-白+灰-22-电商-V3-锁死`（skuDescr）、`[12]=∅`（qty）、`[13]=81ZG0101-1`（toLoc）、`[14]=103D3705-1`（finalToLoc）、`[15]=∅`（id）、`[16]=TP36318715`（palletKey）、`[17]=PALLET`（lpnType）、`[18]=PANTUM`（storerKey）、`[19]=301211000701`（sku）、`[20]=∅`（outType）、`[21]=∅`（notes）、`[22]=∅` | OT,01：计数 0（纯确认） |

### 8.5 复核 RTXRECHECK

| 过程 | 业务参数 | 响应 |
|---|---|---|
| NSPRFRTXRECHECK1-X | `[8]=P2`（printer）、`[9]=∅` | OT,01：10 字段，`[9]=P2` |

### 8.6 未在本日志出现 EXEC 的过程（只取了定义，用户未提交）

STDPK21X、STDPK22X、STDPK23X、STDPK2F4、IQ01/IQ02/IQ05/IQ10/IQ14、RTXRECHECK2-X、PTPALPUT 相关 X 屏的后续、ACCESSORYREVIEW01X 等。重做时如需覆盖这些屏，须另抓日志补样本；不要按猜测拼参数。

---

## 9. 流程时间线（会话 2，19:23:15–19:24 左右）

```
登录 → CG01 → META02 → nspdrfallmsg → META03
 → LL1 → SND00 → M1 → EQID → EQID01 → M2（主菜单）
 → IM2 → IQ → SNL01
 → SNL01IDLKUP（EXEC：只输库位 103A0118-1）→ SNL01S
 → SNL01SKULKUP（EXEC：库位 103A0118-1）→ SNL01IDLKUP（EXEC：序列号 301000116101 + 库位）
 → SNL01SKULKUP（EXEC：库位 103A0117-1）→ SNL01IDLKUP（EXEC：序列号 301181000801 + 库位）
 → IQ04 → RTXPICK → STDPK11
 → STDPK11X-1（EXEC：库位 + LOC）→ STDPK11-1（区组列表）→ STDPK11X（EXEC：库位）
 → STDPK12-1 → STDPK11X-1（EXEC：库位 + PUTAWAYZONE）→ STDPK12X-1（EXEC：库位 + 任务单 G0000252643）
 → STDPKFTH（EXEC：任务单）→ STDPK21（任务明细屏）
 → STDPK2F2（EXEC：任务单 + 序列号 + 库位）→ STDPKFTH（EXEC：任务单）→ STDPK2F2 → STDPKFTH ……（共 10 次，5 个序列号各两次）
 → STDPKESC → STDPKESCX（EXEC：reason=EXIT）→ OT,03 空定义（流程结束）
 → RTXCONSOLIDATION → RTXRECHECK1 → RTXRECHECK1-X（EXEC：P2）→ RTXRECHECK2 → ACCESSORYREVIEW01
 → PTPALPUT01 → PTPALPUT01X（EXEC：托盘 CY4KV003KE → RF,09 错误）→ PTPALPUT01X（EXEC：托盘 CW5PV004R7 → 成功）
 → PTPALPUT02 → PTPALPUT02X（EXEC：14 项托盘上架参数）
 → RTXMOVE → RTXLPB01 → PBT2 → RTXHRB01 → PTTSP01 → RTXLYBRACKETREMOVAL11 → ONESTAGELPNMOVE01 → PM1 → IQ10（只取定义，未提交）
```

关键点：**本次日志没有 STDPK21X / STDPK22X / STDPK23X 的 EXEC**——用户走的是 STDPK2F2（F2 查序列号）+ STDPKFTH 循环，不是经典 STDPK21X 提交流。STDPK21X 提交流、F4（STDPK2F4）均未在本日志出现。

---

## 10. 与原生版假设的差异表（native-app 分支，逐项对照）

| # | 差异 | 严重度 | 实测证据 | 原生版现状 | 重做改法 |
|---|---|---|---|---|---|
| 1 | **OT,00 未解析** | 致命 | SNL01 三个 lookup 全回 OT,00（blob 为结果行） | `WmsResponseParser`：`fields[5]` 不在 {01,02,03,09} 时走 host 锚定回落，最终 `when(type)` 的 else 分支返回 `Empty`；SNL01 查询结果全部丢失 | OT,00 按 OT,01 同形解析（头 9 字段 + blob 行）；OT,05 按空确认处理（只用于 rectype 路由） |
| 2 | **ERROR 被误当结果屏** | 致命 | PTPALPUT01X 成功 OT,01 有数据 → 实测去 PTPALPUT02；STDPK12X-1 OT,02 有数据 → 实测去 STDPKFTH | `ScreenDef.resultScreen` 取 ERROR 指令第 2 参数；`handleDataAfterSubmit` 在“有非空数据行”时跳该屏 | 删掉 `resultScreen` 逻辑；ERROR 只在 RF,09 / 出错时用；成功跳转一律走 IFRECEIVE（类型号=rectype）。此差异直接对应用户反馈“提交完又回到同一屏”（PTPALPUT01X 成功后原生跳回 PTPALPUT01） |
| 3 | **nextScreen 恒为 null** | 致命 | STDPK11X 提交（OT,01 计数 0）后实测去 STDPK12-1 | `ScreenDef.nextScreen` 用 `it.func == "SETSCREEN"` 匹配，但指令记录的 func 是 `SET`（text 才是 `SETSCREEN(...)`），故永远 null；`navigateAfterSubmit` 走不到下一屏，只能停在原屏清输入 toast“已提交” | 改判 `text.startsWith("SETSCREEN(")`（与 `setScreen` 一致），或统一用 `setScreen` |
| 4 | **SENDIF / IFRECEIVE 未实现** | 致命 | 全部 XMITONLY 屏的提交后跳转都由 IFRECEIVE（类型号）决定（§4.2 共 6 个实例） | `submitCurrent` 只处理 NOXMIT 屏的 `sendifTrueTarget`；XMITONLY 屏提交后不评估 IFRECEIVE | 响应后按响应类型号评估 IFRECEIVE（取第一个匹配的）；NOXMIT 屏继续用 SENDIF(TRUE) |
| 5 | **CANCEL / ESC 未实现** | 高 | STDPK21 的 `CANCEL(STDPKESC,1,(TRUE))`；STDPKESCX 提交 `reason=EXIT` | 无 ESC 入口：F4 按钮只是 `goBack()`，`onBackPressed()` 只是 `goBack()`；STDPKESC/STDPKESCX 流不存在 | 按 CANCEL 指令进原因屏；提交 STDPKESCX 时 reason 填 `EXIT`（或用户输入的原因）；F4 按 KEYSTROKE(F4,…) 跳转，不再是单纯返回 |
| 6 | **KEYSTROKE F4 未实现** | 中 | STDPK21 有 `KEYSTROKE(F4,STDPK2F4,1)` | F4 按钮 = `goBack()` | F4 按 KEYSTROKE 指令跳转到目标屏 |
| 7 | **OT,03 空定义处理可疑** | 中 | STDPKESCX 后 OT,03 count 0；实测随后用户回到菜单选 RTXCONSOLIDATION | Toast“完成”+ `goBack()`（回上一屏 STDPKESC） | OT,03 空定义 → 回主菜单 M2（单样本，需再验证，见 §11 第 6 条） |
| 8 | **无 IFRECEIVE 匹配时的回落未定义** | 中 | EQID01 的 OT,05（rectype=5）无匹配 IFRECEIVE，实测去 M2 | 会走 `nextScreen`（恒 null，见差异 3）→ 停在原屏 | 定义回落规则（暂定：无匹配 → 主菜单 M2；单样本，需再验证） |
| 9 | **SEARCHRESULT 屏提交过程未验证** | 中 | STDPK11-1、SNL01S 的 HEADER [7] 为空；本日志 STDPK11-1 无 EXEC（框架直接进 STDPK11X） | `effectiveProcName()` 推导 `"NSPRF"+屏名+"X"`（如 `NSPRFSTDPK11-1X`） | 重做前先抓一条选择器提交（选一行后的 EXEC）再定过程名与参数；不要直接用推导值 |
| 10 | **自定义“查序列号”走了非框架路线** | 高 | 框架从不对 SNL01 本身发 EXEC，只发三个 lookup（SNL01IDLKUP / SKULKUP / LOCLKUP）；且 lookup 回 OT,00（差异 1） | `openSerialQuery()` 直接对 SNL01 发 EXEC 并期望 Data/Data2 | 删自定义直发；按框架走 lookup 屏（F2 → lookup → OT,00 → SNL01S 选行回填） |
| 11 | **locale 与实测不符** | 低 | 登录实测 `en`，META01 实测 `zh` | 登录发 `zh_CN`，META01 发 `zh_CN` | 按实测改（登录 `en`、META01 `zh`）；两者目前都能工作，改只是为了减少差异面 |
| 12 | **SEND 序号排序脆弱点** | 低 | STDPKFTH 两个 seq=22（顺序依赖定义原顺序 + 稳定排序）；STDPK2F2 seq 不连续（1,3,4,5,10）；RTXRECHECK1-X 唯一字段 seq=2 | `sortedBy { it.seq }`（Kotlin 稳定排序），目前与实测一致 | 保持稳定排序；但每个屏的 EXEC 参数须拿 §8 的表逐一对照，不要只信序号 |
| 13 | **已验证正确的部分（不要改）** | — | SEND-only 提交（§3.1，6 个屏逐位验证）；8 字段头 + 过程拆分 + 尾空逗号；pda 确认（响应 `pda<id>`、PONG 后裸 `pda`）；值按名跨屏携带（`fieldValues`）；META01 缓存；OT,03 屏定义解析；RF,09 错误解析；登录 token/仓库解析思路 | — | 重做时原样保留 |

补充：原生版 `WmsSession.splitAppFlag`（去 NSPRF 前缀、末 2 字符拆分）与实测拆分规则一致；`buildParams` 的头字段顺序与实测一致；`QueryResultParser.parseRows` 的 blob 行解析思路与实测一致（但须注意 §1.1 的双编码问题：blob 分隔符有 `%0C` 与 `%250C` 两种形态）。

---

## 11. 重做时必须按实测改的清单

按优先级排序（通用引擎先行，再补屏级细节）：

1. **实现通用响应路由**：响应类型号 = rectype → 按定义顺序评估 IFRECEIVE；ERROR 只在出错时用；删 `resultScreen` 逻辑（差异 2、4）。
2. **解析 OT,00 与 OT,05**：OT,00 按 OT,01 同形解析 blob 行；OT,05 按空确认处理（差异 1）。
3. **修 `nextScreen` 匹配**：指令记录的 func 是 `SET` 不是 `SETSCREEN`，改判 `text.startsWith("SETSCREEN(")`（差异 3）。
4. **实现全套尾部指令求值**：NOXMIT / XMITONLY / SENDIF（TRUE + rectype 条件表达式，含 OR）/ SETSCREEN / IFRECEIVE / SETIFRECEIVE / SETRETIFRECEIVE / KEYSTROKE(F2/F4) / CANCEL / ERROR / MENU / LOOKUPSCREEN / SEARCHRESULT（差异 4、5、6）。
5. **实现查找屏返回规则**：有数据行 → 结果选择屏（SNL01S / STDPK11-1）；校验通过 → 调用者的下一屏（STDPK12X-1）；LOC 与 PUTAWAYZONE 的判定条件需补样本（§4.6）。
6. **OT,03 空定义 → 回主菜单 M2**（差异 7，单样本；重做后拿一次 ESC 流程验证）。
7. **定义无 IFRECEIVE 匹配的回落**：暂定回主菜单 M2（差异 8，单样本：EQID01 的 OT,05）。
8. **删自定义“查序列号”直发**，改走框架 lookup 流（差异 10）。
9. **locale 按实测**：登录 `en`、META01 `zh`（差异 11）。
10. **EXEC 参数逐屏对照**：用 §8 的表逐一核对每个屏的 SEND 顺序与空值占位，重点是 STDPKFTH（双 seq=22）、STDPK2F2（seq 不连续）、STDPKESCX（reason=`EXIT`）。
11. **补抓以下流程再定**：选择器提交（STDPK11-1 / SNL01S 选行后的 EXEC 与过程名）、STDPK21X 提交流（Enter 提交）、F4（STDPK2F4）、IQ01/IQ02 查询流、RTXRECHECK2-X。以上均未在本日志出现，不要按猜测实现。
12. **渲染层按 §2 实现**：类型 0/1/2；`visible=0` 隐藏但 SEND 照提交；`editable=0` 只读但照提交；`upper=true` 强制大写；掩码 `?` 个数 = 最大长度；`required=1` 提交前校验。

---

## 12. 特例清单（确实特殊的屏，默认通用、以下单列）

| 屏 / 过程 | 特殊处 |
|---|---|
| STDPK11X-1 | 同一过程两种 flag（`LOC` / `PUTAWAYZONE`），返回分支不同：LOC 返回 5 行区组 → 显示 STDPK11-1；PUTAWAYZONE 返回 2 行任务号（含当前任务）→ 直接进 STDPK12X-1。判定条件未完全确定（§4.6） |
| STDPKFTH | SEND 序号非 1..N 且有重复（22, 22, 30, 31）；RECEIVE 的 lotattr / lot 序号 32 / 33 跳号，数据映射必须按顺序、不能按序号数值算下标 |
| RTXRECHECK1-X | 唯一 SEND 字段序号是 2（不是 1） |
| STDPKESCX | reason 字段固定填 `EXIT` 提交 |
| STDPK21 | 18 个 SEND 字段的 NOXMIT 展示屏；提交走 STDPK21X（本日志未出现该 EXEC）；挂 F2（STDPK2F2）、F4（STDPK2F4）、CANCEL（STDPKESC）三个出口 |
| SNL01 | 三个字段各挂不同 lookup（sku→SKULKUP、id→IDLKUP、loc→LOCLKUP）；三个 lookup 过程共用同一套 sku/id/loc 字段；序列号填在 sku 字段 |
| M1 / EQID01 | SEND 极少（0 / 3 个），返回 OT,05 而不是 OT,01 |
| LL1 / SND00 | 启动屏，EXEC 参数几乎全空 |
| 登录 NSPRFMETAOT08 | 全日志唯一 2 空格 EXEC；唯一 locale=`en` 的 EXEC；唯一空仓库的 EXEC |
| PTPALPUT01X | 全日志唯一出现 RF,09 错误的 EXEC（托盘号输错 →「输入内容错误」→ 回 PTPALPUT01 重输） |
| STDPK11-1 / SNL01S | SEARCHRESULT 选择屏；HEADER 过程为空，提交过程名未经实测 |
| ACCESSORYREVIEW01 | HEADER 过程是 `ACCESSORYREVIEW01X`（无 `NSPRF` 前缀） |
| EQID | SENDIF 带 OR 条件（rectype=1 或 5 → M2） |
| STDPK11X-1 / RTXRECHECK1-X | HEADER 标题为空（定义里无标题记录），属正常现象 |

---

## 附：解析方法与文件

- 解析脚本：`/tmp/wms-parse/parse.py`（逐行解析 OUT/IN/EVENT，URL decode，输出 `parsed.json`）、`analyze.py`（统计，输出 `analysis.txt`、`biz.json`）、`focus.py`（屏定义抽取，输出 `focus.txt`、`screens.json`）。
- 计数：651 行 = 107 EXEC + 106 响应 + 108 PING + 107 PONG + 2 maxframesize + 2 welcome + 6 EVENT；OT 响应：OT,01 37 次、OT,03 58 次、OT,02 1 次、OT,00 5 次、OT,05 4 次、RF,09 1 次；另有 2 次 `nspdrfallmsg` 与启动类 OT,01。
- 本报告只写结论文件，不改代码。重做原生版时以本报告 §1–§6 的通用引擎为准，§7–§9 为对照表，§11 为实施清单。
