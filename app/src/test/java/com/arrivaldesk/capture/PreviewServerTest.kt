package com.arrivaldesk.capture

import org.junit.Assert.*
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class PreviewServerTest {
    data class Response(val status:Int,val headers:Map<String,String>,val body:ByteArray)
    private fun call(s:LocalPreviewServer,path:String,auth:String?=s.code,body:String?=null,extra:String="",host:String=s.host):Response{
        return Socket("127.0.0.1",s.host.substringAfterLast(':').toInt()).use{socket->
            socket.soTimeout=3000
            val msg=buildString{
                append(if(body==null)"GET " else "POST ");append("$path HTTP/1.1\r\nHost: $host\r\n")
                if(auth!=null)append("Authorization: Bearer $auth\r\n")
                if(body!=null)append("Content-Type: text/plain\r\nContent-Length: ${body.toByteArray().size}\r\n")
                append(extra);append("\r\n");if(body!=null)append(body)
            }
            socket.getOutputStream().write(msg.toByteArray());socket.getOutputStream().flush()
            val response=socket.getInputStream().readBytes()
            val raw=response.toString(Charsets.ISO_8859_1);val cut=raw.indexOf("\r\n\r\n");check(cut>=0)
            val lines=raw.substring(0,cut).split("\r\n")
            Response(lines[0].split(" ")[1].toInt(),lines.drop(1).associate{it.substringBefore(':').lowercase() to it.substringAfter(':').trim()},response.copyOfRange(cut+4,response.size))
        }
    }
    private fun server(control:(RemoteCommand)->Boolean={true})=LocalPreviewServer(
        InetAddress.getByName("127.0.0.1"),0,mapOf("/" to ("text/html" to "Lab".toByteArray())),control)
    @Test fun pairingAndFrameDelivery(){
        server().use{s->
            s.start();assertEquals(12,s.code.length)
            assertEquals(200,call(s,"/",null).status)
            assertEquals(401,call(s,"/api/frame",null).status)
            s.updateFrame(byteArrayOf(1),1,1)
            assertFalse(s.connected)
            assertEquals(204,call(s,"/api/frame").status)
            assertTrue(s.connected)
            s.updateState("""{"mode":"TD3"}""")
            assertEquals("""{"mode":"TD3"}""",call(s,"/api/state").body.toString(Charsets.UTF_8))
            val fixture=BufferedImage(960,540,BufferedImage.TYPE_INT_RGB)
            for(y in 0 until 540)for(x in 0 until 960)fixture.setRGB(x,y,if(x/16%2==0)0xFFFFFF else 0x222222)
            val bytes=ByteArrayOutputStream().also{assertTrue(ImageIO.write(fixture,"jpeg",it))}.toByteArray()
            s.updateFrame(bytes,960,540)
            val r=call(s,"/api/frame")
            assertEquals(200,r.status);assertArrayEquals(bytes,r.body)
            assertEquals("960",r.headers["x-frame-width"]);assertEquals("image/jpeg",r.headers["content-type"])
            val decoded=ImageIO.read(ByteArrayInputStream(r.body))
            assertEquals(960,decoded.width);assertEquals(540,decoded.height)
            assertEquals("no-store, max-age=0",r.headers["cache-control"])
            assertEquals(204,call(s,"/api/frame?after=${r.headers["x-frame-seq"]}").status)
            s.updateFrame(bytes,960,540,true)
            assertEquals(200,call(s,"/api/crop").status)
            s.clearCrop();assertEquals("1",call(s,"/api/crop").headers["x-frame-cleared"])
            s.clearFrames();assertEquals(204,call(s,"/api/frame").status)
        }
    }
    @Test fun remoteCommandsAndRejections(){
        val last=AtomicReference<RemoteCommand>()
        server{last.set(it);true}.use{s->
            s.start()
            assertEquals(401,call(s,"/api/control",null,"focus,.2,.8").status)
            assertNull(last.get())
            assertEquals(202,call(s,"/api/control",body="focus,.2,.8").status)
            assertEquals(RemoteCommand("focus",x=.2f,y=.8f),last.get())
            assertEquals(400,call(s,"/api/control",body="focus,NaN,1").status)
            assertEquals(400,call(s,"/api/control",body="focus,2,1").status)
            assertEquals(400,call(s,"/api/control",body="shell,command").status)
            assertEquals(403,call(s,"/api/control",body="auto",extra="Origin: https://other.example\r\n").status)
            assertEquals(400,call(s,"/api/state",host="evil.example").status)
            assertEquals(RemoteCommand("focus",x=.2f,y=.8f),last.get())
            for(c in listOf("lock","auto","zoom,2","ev,-1","manual,.5","torch,on","assist,off","mode,Portrait","engine,OCR-B","scan,pause","next","disconnect")){
                assertEquals(c,202,call(s,"/api/control",body=c).status)
            }
        }
    }
    @Test fun invalidPairAttemptsAreBounded(){
        server().use{s->s.start();repeat(12){assertEquals(401,call(s,"/api/state","wrong").status)}
            assertEquals(429,call(s,"/api/state").status);assertFalse(s.connected)}
    }
    @Test fun expirationAndClose(){
        val tick=AtomicLong(1)
        LocalPreviewServer(InetAddress.getByName("127.0.0.1"),0,emptyMap(),{true},{tick.get()},100,20).use{s->
            s.start();assertEquals(200,call(s,"/api/state").status);assertTrue(s.connected)
            tick.set(22);assertFalse(s.connected);tick.set(102);assertFalse(s.running)
        }
        val s=server();s.start();s.close();assertFalse(s.running)
        assertTrue(runCatching{call(s,"/api/state")}.isFailure)
    }
}
