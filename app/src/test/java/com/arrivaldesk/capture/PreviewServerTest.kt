
    
  
package com.arrivaldesk.capture

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.util.Base64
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
