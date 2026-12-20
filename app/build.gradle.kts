import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

// 发布签名：密钥不进仓库。环境变量 OPENHC_SIGNING 或 local.properties 里的 openhc.signing 指向一份配置文件
// （storeFile、storePassword、keyAlias、keyPassword）；都没有时正式包不签名，调试包照常用调试密钥。
val signingProperties: Properties? = (
    providers.environmentVariable("OPENHC_SIGNING").orNull
        ?: localProperties.getProperty("openhc.signing")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { path -> Properties().apply { file(path).inputStream().use { load(it) } } }

// 连接参数（openhc-identity.json，格式见 docs/identity.example.json）：不进仓库，构建时从本机目录打进 assets。
// 环境变量 OPENHC_IDENTITY_DIR 优先，其次 local.properties 的 openhc.identity.dir；都没有就不打包，装上后首页提示缺少。
val identityFileName = "openhc-identity.json"
val identityDir: File? = (
    providers.environmentVariable("OPENHC_IDENTITY_DIR").orNull
        ?: localProperties.getProperty("openhc.identity.dir")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.also { dir ->
        val names = dir.listFiles()?.map { it.name }?.sorted()
        require(names == listOf(identityFileName)) {
            "连接参数目录 $dir 里必须只有 $identityFileName（实际：$names），防止把别的私有文件打进安装包"
        }
    }

android {
    namespace = "io.github.gcbond.openhc"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "io.github.gcbond.openhc"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // 这个分支是上游 0.3.0 的全套协议/音频能力 + 安卓 4.1～7.x 车机适配（minSdk 16）。
        // 主线（main）是 0.3.0-android6（minSdk 23，versionCode 400）。
        //
        // versionCode 用三位数：首位 3 = 安卓 4 分支，后两位跟主次版本号走 —— 0.3.2 就是 302。
        // 日常打包（没发 Release）这个号不变；只有正式发 GitHub Release、版本号往上走时才跟着改。
        // 0.3.2 起：「首页显示『快速连接』」做成设置项、默认开着（之前按钮一直在，没有开关），
        // 首页两个按钮照上面两张连法卡片的宽度排：宽屏并排各占一半、左右边线和中间缝隙都压在卡片上，
        // 窄屏（卡片上下排）按钮也上下排、各自满宽。
        // 0.3.3：数据口备用设置号从描述符里数出来（安卓 4.x 上 getAlternateSetting 不可用，
        // 以前写死成 0，把数据口切到没有端点的设置，bulkTransfer 一直立刻返回 -1）；
        // 用户态协议栈的断链判定补上启动宽限和持续时长，判死前先试一次把接口抢回来。
        // 0.3.3（306）：USB 写挪到独立线程（bulkTransfer 同步、原来占着协议线程，OUT 端点一忙就把
        // 读帧和保活全堵住 → 画面卡、保活判死自己断）；读缓冲改成复用（以前每帧新建 64KB）；
        // 断开时记下原因（RST / 重传耗尽 / 挥手 / TIME_WAIT）。
        // 0.3.3（305）：设置里加「记录连接日志」开关（默认开）。关掉后文件不写、logcat 也不打，
        // 协议线程上每秒几十上百条日志的开销全免；顺手把逐帧日志改成只打前 20 帧、
        // 诊断日志复用同一个输出流（以前每行 open/close 一次文件）。
        // 0.3.3（313）：HandlerThread.quitSafely 是 API 18 才有的方法，安卓 4.2.2 车机上直接调会
        // NoSuchMethodError 闪退；统一收进 PlatformCompat.quitThread（低版本退化成 quit()），
        // 补上 CarHotspot、WifiDirectGroup 两处漏掉的版本判断。
        // 0.3.3（315）：首页「快速回连」默认改成关闭（不少车机拨不通，留着容易被误点）。
        // 0.3.3（316）：文案「快速连接」→「快速回连」（拨的是上次连成功过的那台，叫回连才准）。
        // 0.3.4（317）：版本名跟主线对齐成 0.3.4-android4（这一版的内容就是 0.3.4 那一套）。
        // 0.3.4（318）：修「总是 TUN」档点「授权 VPN（必须）」不弹系统授权页（continueStart 里补上
        // VpnConsent.request）；认证失败 NotTrusted 不再被「这次插入已经用过，要拔线重插」盖住。
        // 314：设置里加「有线连接方式」三档——自动（默认，有 VPN 授权走 TUN，没有降级到用户态协议栈）/
        // 总是 TUN / 总是用户态协议栈。车机上常开代理（Clash 之类）时选「用户态协议栈」，两者不抢 VPN。
        // 0.3.5（320）：微信语音期间控制连接和数据连接在送同一份声音，两个播放器各放一遍（糊、闷、像被压住），
        // 数据连接在送时丢掉控制连接那一路（ControlAudioSupersede）；播放器放空恢复时补 flush，
        // 修「同一句话重复播好几遍 / 抢拍」。
        // 0.3.6（321）：「自动连接手机」从开关改成四选一——自动 / 车机客户端模式（默认）/ BLE 广播 / 关闭。
        // 「自动」按车机是否支持 BLE 广播分流；车机客户端模式＝应用启动/回前台就按记住的通道号拨上次那台手机；
        // 关掉正在等广播的 AUTO 会立刻收手。旧布尔键 connect_on_bluetooth 保留做迁移（开→车机客户端，关→关闭）。
        // 首页「快速回连」默认改成开。另修：GM-W（5.1 / API 22）点快速回连闪退（getAchievableFrameRatesFor 是
        // API 23 才有，抛 NoSuchMethodError 把连接线程带崩）。
        // 0.3.7（322）：打通 HiCar 虚拟 Modem 的车机侧通话音频。手机判定「车机能不能接通话音频」只看
        // 服务声明里有没有 256（virmodemmic1）和 512（virmodemspeaker1），两个都有它才把通话声音从
        // 手机本体挪到车机。车机侧补齐了三块：服务声明、虚拟 Modem 的双方向数据会话（523 应答 errorCode
        // 必须 100000）、以及音频编解码链路。
        //   下行（手机 → 车机）：UDP 每包是 `AB ‖ BE16 长度 ‖ IV16 ‖ AES-128-CTR 密文`，解开是 RTP +
        //     12 字节载荷头 + AAC-LC，复用 AudioDepacketizer 拆包，标 route=CALL 走通话音轨播放。
        //   上行（车机 → 手机）：OPTIONS 里 Codec 头写 compressedFlag（1=压缩），手机回的
        //     `AudioParameter: ...;Codec=0` 用的是另一套编号（paraValue：0=AAC、1=PCM），
        //     按 paraValue 解析才知道要发 AAC——早先当成 PCM 发裸数据，手机按 AAC 解，对方一直听不到。
        //   上行端口：车机的 UDP 是 bind 出来的监听口，手机不会先发包，所以回完 SETUP 的 200 就得开始送，
        //     目标地址取手机 SETUP 里 client_port 给的那个口，逐包指定。
        // 0.3.8（323）：三处修正。
        //   1) 通话中车机音量键不起作用：通话那一路按 USAGE_VOICE_COMMUNICATION 建音轨，系统把它算在
        //      STREAM_VOICE_CALL 上；但我们没走通话模式（不调 setMode），车机以为在放媒体，音量键只调
        //      STREAM_MUSIC。rk3399 实测：通话中按三次音量加，STREAM_MUSIC 1→3，STREAM_VOICE_CALL 一直是 1。
        //      现在通话声音在响时前台窗口把音量键接住，改成调 STREAM_VOICE_CALL。
        //   2) 语音助手回答声音偏小：低版本（安卓 7.x 及以下）原来退回 USAGE_ASSISTANCE_SONIFICATION，
        //      被系统映射成 STREAM_SYSTEM（rk3399 是 5/15，而 STREAM_MUSIC 是 11/15）。改为退回 USAGE_MEDIA，
        //      跟音乐同一个音量档；安卓 5.0 以下按 streamType 建音轨那条路径本来就走 STREAM_MUSIC，不受影响。
        //   3) 快速回连记住的通道号连上后没走通握手就被手机关掉（撞上 PBAP/MAP 这类系统服务通道）时，
        //      现在会发 RememberedChannelStale 让调用方清号，免得下次回连又先在那个错号上白撞一次。
        //   4) 不分流的手机（鸿蒙 4.2 实测）把小艺的声音混在媒体那一路里，原来「语音助手在用就压低媒体」
        //      等于把小艺自己压到三成；现在只在助手的声音另有单独一路时才压低。

        //   5) 378：外挂 USB 蓝牙（dongle）路径的 SDP 只报 1 条 FE35，手机拿不到第二条连接来协商
        //      WiFi 数据通道，认证通过后 9 秒零字节直接 DISC。现在控制服务在 SDP 里多报 2 条别名
        //      通道（对齐原生车机的 3 条 FE35），别名通道的数据统一回流到控制通道处理。
        //   6) 379：378 实测证明报 3 条 FE35 没用 —— 手机收到 3 条后仍只建一条通道。真正的差别在
        //      通道号：两条成功路径（原生 rk3399 系统蓝牙、377 系统蓝牙）都是 FE35 → 通道 4、
        //      FE36 → 通道 7，而 dongle 按登记顺序给的是 1 / 2。现在固定成 4 / 7。
        //   7) 380：379 把通道号对齐后，nearby 内容（169B 首包、tag2+tag4 应答、tag4=FE36 UUID）
        //      和 0x8003 帧都与原生金标准逐字节一致，手机仍不发 7f84。差别在链路密钥的认证性：
        //      原生两条成功路径的 HCI 事件 0x08 都是 `00 0x00 02`（已认证），我们一直是 `01`（未认证）。
        //      现在 IO 能力改 DisplayYesNo + 要求 MITM，走 Numeric Comparison 拿已认证密钥。
        //   8) 381：380 实测发现 IO 能力改动根本没生效 —— 手机发 EVT 0x17 要密钥时我们回了
        //      持久化密钥，控制器直接拿旧密钥加密，全程不走 SSP，所以还是「只加密未认证」。
        //      现在解析事件 0x08 的 enable 位图（bit1 = 已认证），一旦发现「只加密未认证」
        //      就立刻把这条密钥作废（内存 + 持久化 + 控制器），下次重连必然走完整 SSP。
        //   9) 382：381 证明 SSP 真的走通了（手机回 IO 能力应答、EVT 0x33 数字确认、0x36 配对完成），
        //      但事件 0x08 仍是 01。原因：认证要求字节是位图，bit0=Dedicated Bonding、
        //      bit1=MITM，380/381 回的 0x01 根本没置 MITM。现在回 0x02。
        //  10) 383：382 证明 MITM 这条路彻底死了 —— SSP 完整走通（0x32→0x33→0x36），
        //      0x08 依然 01，CSR8510 固件根本不报认证位。重新逐帧解金标准 rk_native2.cfa 后确认：
        //      (a) 原生全程无 SSP 事件，只靠 CMD 0x040B 复用持久化密钥，0x08 就报 02；
        //      (b) 原生根本没发 0x0C20（所以「AuthEnable 改 1」这条判断是错的，撤回）；
        //      (c) 原生 tag6 回的就是 0x01，我们本来一致，不改；
        //      (d) 原生车机是服务端，手机先发 hello（#1075），不做反向拨号。
        //      因此 383 只做三件事：IO 能力退回 NoInputNoOutput（免掉手机确认框）、
        //      撤掉 381「见到 0x01 就作废密钥」（金标准恰恰是复用密钥）、
        //      CoD 对齐原生的 0x1A0110。
        //  11) 384：383 实测（用户手动删掉手机侧配对记录后重扫）终于把整条链路跑通了：
        //      配对成功（0x32→0x33→0x36）、链路加密、控制通道握手、认证三轮全过、
        //      0x8003 应答已发出、热点就绪。但手机在 0x8003 之后 9.3 秒零字节，然后 DISC。
        //      决定性差异：**链路模式变化事件 0x14**。我们每次连上、认证结束就收到
        //      `00 80 00 02 1e 03`（curr_mode=0x02 = Sniff，链路休眠），
        //      而三份金标准（rk_native2 / rk_sys / tnt_ok）全程 0 次这条事件。
        //      链路休眠后数据发不出去，HiCar 的数据通道协商永远到不了手机。
        //      现在：连上就退一次 Sniff，之后每次收到 Mode Change→Sniff 立刻发
        //      Exit Sniff Mode(0x0404) 把链路拉回 Active。
        //  12) 385：384 实测链路彻底跑通（配对/加密/握手/认证三轮/热点全过），但手机在 0x8003
        //      之后 2.9 秒零字节、重发 SDP 然后断开。逐帧对比金标准 #1099 发现**真正的根因**：
        //      0x8002（PAKE 服务端确认）金标准 payload 是三个字段
        //        {"kcfData":"…", "challenge":"…", "epk":"…"}
        //      我们只回了 kcfData（188 字节 vs 金标准 988 字节）。手机拿不到车机的 PAKE
        //      挑战和临时公钥，派生不出一致的会话密钥，于是 0x8003（AES-GCM 加密的
        //      exAuthInfo）根本解不开 —— 报文本身逐字节都对，但手机没有密钥。
        //      现在 pakeServerConfirm 补上 challenge 与 epk。
        //  13) 386：385 的 0x8002 改动是**错的，已回滚** —— 我误把手机发来的 0x0002
        //      （C2H，带 challenge/epk，988 字节）当成车机的应答。核对三份金标准的车机
        //      0x8002（rk_native2 #1101、rk_sys #1093、tnt_ok #268/517/649）全是
        //      198 字节、只有 kcfData。385 日志的另一收获：Exit Sniff 确实生效了
        //      （EVT 0x0E 回 0104040c），但退出后手机仍 5 秒零字节。
        //      现在唯一剩下的硬差异是控制器 ACL MTU：金标准 1021（757 字节单包），
        //      dongle 只有 679（必须拆 683+82）。所以把 RFCOMM MAX_FRAME_SIZE
        //      从 990 降到 650，让所有帧（含 0x8003 加密报文）都能单包发出。
        //  14) 387：386 实测证明「降 RFCOMM MTU」无效 —— 0x8003 的 body 有 747 字节，
        //      650 仍然要拆两个 RFCOMM 帧，而且手机还是 10 秒零字节。
        //      逻辑上死结：要让 0x8003 成为单帧需 RFCOMM MTU ≥ 747（→ ACL ≥ 756），
        //      但 dongle 自报 ACL MTU 只有 679，两者无法同时满足。
        //      金标准能过是因为它 ACL MTU = 1021。所以现在直接忽略 dongle 自报的 679，
        //      ACL 强制按 1021 单包发送（679 只是保守上报值，bulk 端点实测接受更大包）。
        //      RFCOMM MAX_FRAME_SIZE 同时回到 990，与金标准一致。
        //  15) 388：387 实测**严重退步** —— 0x8001 刚发出 0.25 秒手机就 DISC，连 0x0002 都没走到。
        //      证明 CSR8510 确实发不出超过自报 MTU(679) 的 ACL 包（控制器静默丢弃/截断），
        //      必须尊重 controllerAclMtu。已回滚 387 的强制 1021。
        //      同时把事件掩码逐字节对齐金标准 rk_native2.cfa rec836：`ff ff ff ff ff ff bf 3d`
        //      （我们原来是 `ff ff ff ff ff 9f 7b 00`，把 0x32 IO Capability Response 等
        //      一整片事件关掉了，SSP 中间结果完全看不到）。
        //  16) 389：388 跑通了全链路（配对/加密/握手/认证三轮/0x8003 已发/热点就绪），
        //      但手机仍 9.5 秒零字节后 DISC。0x8003 报文与金标准 #1105 逐字节一致。
        //      唯一剩下的硬差异：金标准 757 字节是**单包**出去的（MTU 1021），
        //      我们拆成 679+78。复核 l387.txt 发现 387 崩链那一刻根本没发过大包，
        //      所以「强制单包会崩」从没被真正验证。现在 payload ≤ 1021 一律单包。
        //  17) 390：389 实测证明单包发送不可行（0x8001 的 999 字节 bulkTransfer 返回成功，
        //      手机 0.26 秒后重发 SABM —— 包没到对端）。已回滚，重新尊重自报 MTU 679。
        //      388 的关键事实：0x8003 报文与金标准 #1105 **逐字节一致**
        //      （body 747、exAuthInfo 620 hex、RFCOMM 头 39ffd60501、credit=1），
        //      且我们能解开手机的加密 0x0003 并验签 → PAKE 会话密钥双方一致。
        //      手机若解密失败会回 inform(errorCode)，它什么都没回、链路闲置进 Sniff，
        //      说明包压根没到对端。差别在时序：0x8003 是在刚收完手机 1007 字节后
        //      115ms 连发两个 OUT 分片；而 0x8001 成功那次发送前链路是空闲的。
        //      现在分片之间留 15ms 间隔，让控制器先把接收方向排空。
        //  18) 391：390 的「分片之间留 15ms」实测无效（手机仍 9.5 秒零字节）。
        //      把 388 的两帧并排看，差异只剩一处：
        //        · 0x8001 990 字节满帧 → ctrl=0xEF（P/F=0）、**无 credit**、ACL 拆 679+320 → 手机收下了
        //        · 0x8003 747 字节     → ctrl=0xFF（P/F=1）、**带 credit=1**、ACL 拆 679+78 → 手机零响应
        //      两帧内容都与金标准逐字节一致，PAKE 密钥也一致（我们能解开手机 0x0003 并验签）。
        //      手机若解密失败会回 inform(errorCode)，它什么都没回 → RFCOMM 层就没把帧交上去。
        //      金标准的 0x8003 也带 credit，但它是**单 ACL 包**发出的（MTU 1021），不跨分片。
        //      结论：手机重组「跨 ACL 分片 + 带 credit」的帧会错位。
        //      现在把控制器的 ACL MTU 注入 RfcommMux，凡会跨分片的帧一律不带 credit。
        //  19) 392：391 证明 credit 不是根因（去掉 credit 后手机仍 9.5 秒零响应）。
        //      已排除的传输组合：两个 RFCOMM 帧各自单 ACL 包（386）、跨分片带 credit（388）、
        //      强制单 ACL 包（389，更糟）、跨分片加 15ms 间隔（390）、跨分片不带 credit（391）。
        //      报文内容与金标准逐字节一致；PAKE 密钥也一致（377 走系统蓝牙完整投屏成功）。
        //      剩下唯一没试的时序：0x8003 是在**刚收完手机 1007 字节后 115ms** 发出的，
        //      而 0x8001 成功那次发送前链路已空闲。CSR8510 在接收方向未排空时
        //      收下 OUT 却不上报配额，包直接丢。现在大帧发送前先等接收方向静默 80ms。
        // 【版本号修正】0.3.8 是本分支对外的主次版本号（324 起一直是 0.3.8-android4）。
        // 之前调试时一路把 versionName 加到 0.3.67，那是把构建序号写进了版本名，属于错误，
        // 已统一改回 0.3.8-android4。构建序号只在 versionCode 里递增（324 → 325）。
        //
        // 【325 的内容】外挂 USB 蓝牙（用户态 HCI/L2CAP/SDP/RFCOMM），详见 CHANGELOG。
        // 调试过程中试过又回退的方案（已无代码残留）：
        //   · chunkMax 抬到 760 让 0x8003 单包（394，未验证到）
        //   · AuthEnable=1 + 兜底 6 秒（395，Mate 40 仍退化 legacy PIN，无效）
        //   · EIR 0x0C52 写设备名（396/397，CSR8510 接受但顶掉名字，无效）
        //   · CoD 0x240404（396，无效）
        //   · aclPayloadLimit / 等接收静默 / 均匀分片（391/392/393，均无效）
        // 最终保持：完全尊重控制器自报 MTU（679）、AuthEnable=0、兜底 3 秒、
        // CoD 0x1A0110、不发 EIR。当前卡点记录见 docs/ 下的卡点文档。
        // 【0.4.0】合并 phone-relay 的 0.3.9 中转模式（relay）：中转端只转发音视频、
        // 本机不投屏；接收端按渠道分播放器，有线中转支持多网卡/记忆中转 IP。
        // 同时包含外挂 USB 蓝牙（用户态 HCI/L2CAP/SDP/RFCOMM）的扫码修复与快速回连。
        versionCode = 326
        versionName = "0.4.0-android4"
        // 方法数超过 64K，安卓 4.x 要用 MultiDex 分包（5.0 起系统自带）。
        multiDexEnabled = true
    }

    sourceSets {
        getByName("main") {
            identityDir?.let { assets.srcDir(it) }
        }
    }

    signingConfigs {
        signingProperties?.let { props ->
            create("release") {
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // 代码压缩等协议层稳定后再开；开之前要先补齐保留规则。
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources {
            // BouncyCastle（core:auth 用）和 jspecify 都带了这份 OSGi 清单，打包时重名；安卓用不到 OSGi 清单。
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(project(":core:common"))
    // 会话编排：把四个协议层串成一次有线连接，执行器用 java.net，安卓上直接用。
    implementation(project(":core:session"))
    implementation(project(":platform"))
    // 连接状态用 StateFlow 交给界面。
    implementation(libs.kotlinx.coroutines.core)
    // Dispatchers.Main 的实现。只引 core 的话 Main 调度器是 missing，
    // launch(Dispatchers.Main) 会抛 IllegalStateException 直接闪退（安卓 5.1 上实测）。
    // 主线靠 Compose 的传递依赖带进来；本分支不用 Compose，必须显式声明。
    implementation(libs.kotlinx.coroutines.android)
    // 无线连接页显示配对二维码（Apache-2.0）。
    implementation(libs.zxing.core)

    // android4-support 分支：不用 Compose（最低 API 21），界面用传统 View。
    // core-ktx 1.12.0 的 minSdk 是 14，能在安卓 4.1 上跑；activity 用系统 Activity + startActivityForResult。
    implementation("androidx.core:core-ktx:1.12.0")
    // 安卓 4.1～4.4 上支持 MultiDex 分包（72k 方法超过单 dex 上限）。5.0 起系统自带，这个库会自动跳过。
    implementation("androidx.multidex:multidex:2.0.1")

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
