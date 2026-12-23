package app.ghostly.desktop

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.net.Socket

/** Confirm the server side of THIS established IPv4 loopback connection before sending a credential.
 * Checking only a port (or that some Xray is alive) is insufficient across reconnects. */
internal object WindowsTcpOwner {
    internal interface Api : StdCallLibrary {
        fun GetExtendedTcpTable(table: com.sun.jna.Pointer?, size: IntByReference, sort: Int, af: Int, klass: Int, reserved: Int): Int
    }
    private val api: Api by lazy { Native.load("iphlpapi", Api::class.java) }
    fun isPeer(socket: Socket, child: Process): Boolean = try {
        child.isAlive && find(socket, child.pid()) && child.isAlive
    } catch (_: Exception) { false } catch (_: LinkageError) { false }

    private fun find(socket: Socket, pid: Long): Boolean {
        val n = IntByReference(0)
        if (api.GetExtendedTcpTable(null,n,0,2,5,0) != 122) return false
        repeat(3) {
            if (n.value !in 4..8_388_608) return false
            Memory(n.value.toLong()).use { m ->
                when (api.GetExtendedTcpTable(m,n,0,2,5,0)) {
                    122 -> Unit
                    0 -> {
                        val count = m.getInt(0)
                        if (count < 0 || 4L + count * 24L > m.size()) return false
                        fun port(v:Int) = ((v and 255) shl 8) or ((v ushr 8) and 255)
                        return (0 until count).any { row ->
                            val i = 4L + row * 24L
                            m.getInt(i) == 5 && m.getInt(i+4) == 0x0100007f && m.getInt(i+12) == 0x0100007f &&
                                port(m.getInt(i+8)) == socket.port && port(m.getInt(i+16)) == socket.localPort &&
                                m.getInt(i+20).toUInt().toLong() == pid
                        }
                    }
                    else -> return false
                }
            }
        }
        return false
    }
}
