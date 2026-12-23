package app.ghostly.desktop

import app.ghostly.core.model.ExtraProxy
import app.ghostly.core.xray.ExtraSocksRoute
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.MessageDigest

/** Only bounded protocol headers are buffered. Never resolve a CONNECT domain on the host. */
internal object ExtraSocksWire {
    val loop: InetAddress = InetAddress.getByAddress(byteArrayOf(127,0,0,1))
    private fun Socket.input() = DataInputStream(getInputStream())
    private fun DataInputStream.take(n:Int) = ByteArray(n).also(::readFully)
    private fun Socket.send(vararg v:Int) = getOutputStream().write(ByteArray(v.size) { v[it].toByte() })
    fun reject(c:Socket,code:Int = 2) = c.send(5,code,0,1,0,0,0,0,0,0)
    fun accept(c:Socket,x:ExtraProxy):Boolean {
        val i=c.input()
        if (i.readUnsignedByte()!=5) return false
        val methods=i.take(i.readUnsignedByte())
        val m=if (x.auth) 2 else 0
        if (m.toByte() !in methods) { c.send(5,255);return false }
        c.send(5,m)
        if (!x.auth) return true
        if (i.readUnsignedByte()!=1) return false
        val u=i.take(i.readUnsignedByte()); val p=i.take(i.readUnsignedByte())
        val valid=MessageDigest.isEqual(u,x.user.encodeToByteArray()) and MessageDigest.isEqual(p,x.pass.encodeToByteArray())
        c.send(1,if (valid) 0 else 1)
        return valid
    }
    fun authenticate(s:Socket,port:Int,route:ExtraSocksRoute,child:Process) {
        s.soTimeout=6_000
        s.connect(InetSocketAddress(loop,port),2_000)
        check(WindowsTcpOwner.isPeer(s,child))
        val i=s.input()
        s.send(5,1,2)
        check(i.readUnsignedByte()==5 && i.readUnsignedByte()==2)
        val u=route.user.encodeToByteArray();val p=route.password.encodeToByteArray()
        s.getOutputStream().write(byteArrayOf(1,u.size.toByte())+u+byteArrayOf(p.size.toByte())+p)
        check(i.readUnsignedByte()==1 && i.readUnsignedByte()==0)
    }
    fun frame(s:Socket):ByteArray {
        val i=s.input()
        val h=i.take(4)
        if (h[0]!=5.toByte() || h[2]!=0.toByte()) throw IOException("SOCKS frame")
        val addr=when(h[3].toInt()) {
            1 -> i.take(4)
            4 -> i.take(16)
            3 -> i.readUnsignedByte().let { n -> if (n==0) throw IOException("SOCKS domain"); byteArrayOf(n.toByte())+i.take(n) }
            else -> throw IOException("SOCKS address")
        }
        return h+addr+i.take(2)
    }
    fun udpLocal(frame:ByteArray,reply:Boolean):Boolean {
        if (frame[3].toInt() !in setOf(1,4)) return false
        val addr=InetAddress.getByAddress(frame.copyOfRange(4,frame.size-2))
        val port=((frame[frame.size-2].toInt() and 255) shl 8) or (frame.last().toInt() and 255)
        return if (reply) addr==loop && port>0 else addr.isLoopbackAddress || addr.isAnyLocalAddress
    }
    fun connectTo(s:Socket,host:String,port:Int) {
        require(port in 1..65535)
        val domain=host.removePrefix("[").removeSuffix("]")
        val addr = if (domain.contains(':')) {
            // InetAddress only sees a numeric literal; never pass a DNS name here.
            require('%' !in domain && domain.all { it in "0123456789abcdefABCDEF:." })
            val ip=InetAddress.getByName(domain).address
            byteArrayOf(if(ip.size==16) 4 else 1)+ip
        } else {
            val b=java.net.IDN.toASCII(domain).encodeToByteArray(); require(b.size in 1..255)
            byteArrayOf(3,b.size.toByte())+b
        }
        s.getOutputStream().write(byteArrayOf(5,1,0)+addr+byteArrayOf((port ushr 8).toByte(),port.toByte()))
        check(frame(s)[1]==0.toByte())
    }
    fun socket()=Socket(Proxy.NO_PROXY)
    fun close(s:Socket?) { try { s?.close() } catch (_:IOException) {} }
}
