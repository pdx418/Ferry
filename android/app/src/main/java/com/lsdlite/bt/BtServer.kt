package com.lsdlite.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * 蓝牙 SPP 服务端（手机当服务端，电脑当客户端连进来）。
 *
 * 为什么手机当服务端：Android 的 RFCOMM 服务端实现成熟稳定；Windows 那边
 * 服务端在某些驱动/系统组合下会挂（文档记录过 10049），虽然本机实测 bind
 * 是通的，但把主控权放在 Android 更保险，且电脑端用原生 socket 当客户端
 * 最省事。
 *
 * ★ 这里刻意踩过的三个坑（见工具文档），每一处都在注释里标明了原因：
 *   1. accept() 成功后**绝不能** close serverSocket —— 那会连带拆掉刚建立的
 *      连接，表现为「连上即断、反复重连」。
 *   2. accept() 是阻塞的，必须在独立线程；不能在调度线程里同步调。
 *   3. close() 时**先关 serverSocket**，才能打断阻塞中的 accept()。
 */
class BtServer(
    private val adapter: BluetoothAdapter,
    /**
     * 本机设备名。
     *
     * **当前未使用** —— HELLO 帧统一由 `BtEngine.onChannelReady` 发
     * （那里能直接读 SettingsStore，比这里转一手更准），本类不再重复发。
     *
     * 保留这个参数是为了不动构造签名（`BtController` 和单测都在用）。
     */
    @Suppress("unused")
    private val aliasProvider: () -> String,
    /** 建连/断开等状态变化。回调都在后台线程。 */
    private val listener: Listener,
) {

    interface Listener {
        /** 一台电脑连进来了。 */
        fun onConnected(device: BluetoothDevice, channel: BtChannel)

        /** 连接断开（含从未连上过的情况）。 */
        fun onDisconnected(reason: String)

        /** 状态文字，给界面显示。 */
        fun onStatus(text: String)
    }

    private var serverSocket: BluetoothServerSocket? = null
    private var clientSocket: BluetoothSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var connected = false

    /**
     * 「有在途 accept」标志。
     *
     * 没有它的话，界面每 500ms 刷一次就可能重复调 [startListening]，
     * 每次都新建一个 serverSocket，把状态打回「等待连接」，并且旧 socket
     * 泄漏、端口/服务记录冲突。
     */
    @Volatile
    private var acceptInFlight = false

    val isRunning: Boolean get() = running
    val isConnected: Boolean get() = connected

    /**
     * 开始监听。幂等：已经在监听或已连接时直接返回。
     *
     * 内部起一个独立线程跑阻塞的 accept()，绝不占用调用方线程。
     */
    @SuppressLint("MissingPermission")
    fun startListening() {
        if (running || acceptInFlight) {
            Log.d(TAG, "startListening 忽略：running=$running acceptInFlight=$acceptInFlight")
            return
        }
        val server = try {
            adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)
        } catch (e: SecurityException) {
            listener.onStatus("没有蓝牙权限")
            listener.onDisconnected("缺少 BLUETOOTH_CONNECT 权限")
            return
        } catch (e: IOException) {
            listener.onStatus("蓝牙监听失败")
            listener.onDisconnected("监听失败：${e.message}")
            return
        }

        serverSocket = server
        running = true
        acceptInFlight = true
        listener.onStatus("等待电脑连入…")

        acceptThread = Thread({
            // ★ accept 必须**循环**，不能只接一次。
            //
            // 曾经的 bug：这里只调一次 accept()，接完就把线程结束掉。
            // 后果非常隐蔽 —— 第一次连接一切正常（界面刷新、能发文件），
            // 但断开之后再也没有人 accept，于是：
            //   · 第二次连接时蓝牙栈层 STATE_CONNECTED 已经建立，
            //     但 App 层 accept() 永远不返回
            //   · 界面一直停在「已就绪」，看起来像"连上了但没反应"
            //   · 点发送拿到的是过期的连接状态，必然失败
            // 用户看到的就是「连不上 / 连上不刷新 / 点发送就断」。
            while (running) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    acceptInFlight = false
                    // running=false 说明是 stop() 主动关的，正常退出
                    if (running) {
                        Log.w(TAG, "accept 失败：${e.message}")
                        running = false
                        runCatching { serverSocket?.close() }
                        serverSocket = null
                        listener.onStatus("监听中断")
                        listener.onDisconnected("监听中断：${e.message}")
                    }
                    return@Thread
                }

                acceptInFlight = false

                // ★★ 这里**绝不能** server.close()。
                // Android 实测关闭 LISTENING socket 会把刚建立的 RFCOMM
                // 连接一起拆掉，主机侧看到的就是「连上即断」。
                // 监听保持到显式 stop() 再关。

                // 同一时间只服务一条连接。已经有活着的连接就先拒掉新的，
                // 否则两条连接同时读写同一个引擎状态会互相踩。
                if (connected) {
                    Log.w(TAG, "已有连接在跑，忽略这次 accept")
                    runCatching { socket.close() }
                    continue
                }

                // ★ onAccepted 必须放独立线程跑。
                //
                // 它会一直占用到「用户点接受/拒绝」甚至「整个文件传完」，
                // 如果直接在 accept 循环里同步调用，这段时间 accept 循环
                // 完全被卡住 —— 用户在手机上取消之后，accept() 可能抛
                // IOException、把 running 置 false，监听就彻底停了。
                //
                // 实测症状：取消一次传输后，RFCOMM 的 STATE_LISTENING
                // 变成 DISCONNECTED，之后再也连不上（WSA 10049）。
                Thread({ onAccepted(socket) }, "ferry-bt-accepted").apply {
                    isDaemon = true
                    start()
                }
                // 连接断开后，客户端那条 socket 由 BtEngine/BtController
                // 负责关闭；这里继续循环等下一次连入。
            }
        }, "ferry-bt-accept").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun onAccepted(socket: BluetoothSocket) {
        clientSocket = socket
        connected = true

        // 尽量把 socket 缓冲区调大，让数据在用户态排队、减少每次 write 的
        // 往返等待。部分 ROM 不支持这个选项，失败不影响功能。
        //
        // 注意：这不改变 ACL 包类型（真正瓶颈），只是减少 syscall 层面的停等。
        runCatching {
            // BluetoothSocket 没有公开的 setSocketOption API（hidden）。
            // 用反射调，失败就跳过 —— 这个优化是可选的，不该影响功能。
            val m = socket.javaClass.getMethod("setSocketOpt", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            m.invoke(socket, JAVA_SOCK_BUF_SIZE, 512 * 1024)
        }.onFailure { BtController.note("发送缓冲调优跳过：${it.javaClass.simpleName}") }

        val channel = try {
            BtChannel(socket.inputStream, socket.outputStream)
        } catch (e: IOException) {
            Log.w(TAG, "取流失败：${e.message}")
            cleanupConnection()
            listener.onDisconnected("取流失败：${e.message}")
            return
        }

        // ★ 这里**不**发 HELLO。
        //
        // 原来 onAccepted 和 BtEngine.onChannelReady 各发了一次，对端会
        // 收到两条一模一样的 HELLO。更麻烦的是 BtEngine 那边的 readLoop
        // 会把它当成「对端打招呼」再更新一次 alias，日志里也重复两遍。
        //
        // HELLO 统一由 BtEngine.onChannelReady 发 —— 那里能拿到
        // SettingsStore 里的 alias，是更准确的来源。
        val name = runCatching { socket.remoteDevice?.name }.getOrNull() ?: "电脑"
        listener.onStatus("已连接 $name")
        listener.onConnected(socket.remoteDevice, channel)
    }

    /** 主动断开当前连接（保留监听）。 */
    fun disconnect() {
        connected = false
        runCatching { clientSocket?.close() }
        clientSocket = null
        if (running) listener.onStatus("等待电脑连入…")
    }

    /**
     * 客户端那条连接没了（被对端断开、或引擎那边发现链路死了）。
     *
     * 只清 [connected] 标志，**不动 serverSocket** —— accept 循环还靠它
     * 等下一次连入。少了这一步，accept 循环里的「已有连接在跑」判断会
     * 永远为真，后续所有新连接都被拒掉，表现是「第一次能连、之后再也连不上」。
     */
    fun onClientGone() {
        connected = false
        // ★ 必须先关掉这条 RFCOMM 句柄再清引用。
        //
        // 原来只是 `clientSocket = null`，句柄本身没有 close —— 垃圾回收
        // 不保证及时，于是本地 BT 端点会一直被占着。表现是：手机断开后
        // 电脑端重新连接报 **WSA 10048（本地蓝牙端点已被绑定）**，
        // 用户以为要等很久、或者以为蓝牙坏了，实际是这个句柄没释放。
        runCatching { clientSocket?.close() }
            .onFailure { Log.w(TAG, "关闭客户端 socket 失败：${it.message}") }
        clientSocket = null
    }

    /** 彻底停止：先关监听打断 accept，再关连接。 */
    fun stop() {
        running = false
        acceptInFlight = false
        // ★ 顺序很重要：先关 serverSocket 才能让阻塞中的 accept() 立刻返回
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
        cleanupConnection()
    }

    private fun cleanupConnection() {
        connected = false
        runCatching { clientSocket?.close() }
        clientSocket = null
    }

    companion object {
        private const val TAG = "FerryBt"

        /**
         * 自定义 SPP UUID。
         *
         * 为什么不用标准的 `00001101-0000-1000-8000-00805F9B34FB`：
         * 本机上另一个程序（phone-connect-desk 的 run_service.py）也用标准
         * SPP UUID 连同一台手机，两边抢同一个服务记录。实测症状非常绕：
         * 手机端 `accept()` 成功、界面显示「已连接」，但电脑端 `connect()`
         * 稳定报 `WSA 10048（地址已被占用）` —— 看起来像系统残留，实际是
         * 两个程序在抢。
         *
         * 换成自定义 UUID 后两边各用各的服务记录，可以共存。
         * 代价：不再和任何"标准 SPP"工具互通 —— 但蓝牙这条通道本来就只
         * 给 Ferry 自己用，不需要互通。
         *
         * 该值必须与桌面端 bt/protocol.rs 中的 SPP_UUID_BYTES 完全一致。
         * 它由 uuid5 从固定名字派生，不是随机生成的，改之前想清楚：
         * 换了就得两端一起换，旧版连不上新版。
         */
        val SPP_UUID: UUID = UUID.fromString("E691D39A-840D-5D52-AEA2-D276257C6D9A")

        /**
         * 服务名。会出现在 SDP 记录里，电脑端按 UUID 找服务，不靠这个名字。
         * 但名字太通用（如 "SPP"）时某些系统会混淆，所以带上前缀。
         */
        const val SERVICE_NAME = "Ferry"

        /**
         * `java.net.SocketOptions.SO_SNDBUF` 的值（标准库没有导出这个常量）。
         *
         * 用数值而不是引用常量，是因为 `SocketOptions` 是隐藏类；
         * 0x1003 在 Android 各版本上是稳定的。
         */
        private const val JAVA_SOCK_BUF_SIZE = 0x1003

        /**
         * 已配对设备列表。
         *
         * 本方案不做扫描发现 —— 要求用户先在系统设置里配对好，这里只列出
         * 已经配对的。这样既省掉 BLUETOOTH_SCAN 的复杂流程，也不需要
         * 处理配对 UI。
         */
        @SuppressLint("MissingPermission")
        fun pairedDevices(adapter: BluetoothAdapter): List<BluetoothDevice> = try {
            adapter.bondedDevices?.toList() ?: emptyList()
        } catch (e: SecurityException) {
            Log.w(TAG, "读已配对设备失败：${e.message}")
            emptyList()
        }

        /** 设备是不是「电脑」。蓝牙 Class of Device 里 major class 2 是电脑。 */
        @SuppressLint("MissingPermission")
        fun isComputer(device: BluetoothDevice): Boolean = try {
            val cod = device.bluetoothClass?.majorDeviceClass ?: -1
            // 256 = COMPUTER（Laptop/Desktop/Server 都在这一类）
            cod == 256
        } catch (e: SecurityException) {
            false
        }

        @SuppressLint("MissingPermission")
        fun nameOf(device: BluetoothDevice): String = try {
            device.name?.takeIf { it.isNotBlank() } ?: "未命名设备"
        } catch (e: SecurityException) {
            "未授权"
        }
    }
}

/** 蓝牙通道用的 JSON。和 LocalSend 的 LsJson 分开，两套协议互不影响。 */
val LsJsonBt: kotlinx.serialization.json.Json = kotlinx.serialization.json.Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    isLenient = true
}

/** 未用到但保留：把输入/输出流组合成 channel 的便利函数。 */
internal fun channelOf(input: InputStream, output: OutputStream) = BtChannel(input, output)
