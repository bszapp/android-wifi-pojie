package io.github.bszapp.wifitoolbox.service

import android.util.Xml
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/** IGD requests use the same ownership checks as the radio's NAT-PMP requests. */
internal class GatewaySoap(private val mapping: (JSONObject) -> JSONObject) {
    private val started = System.nanoTime()
    private val service = "urn:schemas-upnp-org:service:WANIPConnection:1"
    private val envelope = "http://schemas.xmlsoap.org/soap/envelope/"
    private class Fault(val code: Int, val reason: String) : Exception(reason)

    fun identifier(iface: String): String {
        // UUIDv5 in the DNS namespace, stable across restarts.
        val dns = UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8")
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(ByteBuffer.allocate(16).putLong(dns.mostSignificantBits).putLong(dns.leastSignificantBits).array())
        val bytes = digest.digest("wifitoolbox.$iface".toByteArray())
        bytes[6] = (bytes[6].toInt() and 15 or 80).toByte()
        bytes[8] = (bytes[8].toInt() and 63 or 128).toByte()
        val buffer = ByteBuffer.wrap(bytes)
        return "uuid:" + UUID(buffer.long, buffer.long)
    }

    fun respond(peer: String, xml: String, publicIp: String): JSONObject {
        var status = 200
        val result = try {
            require("<!" !in xml && '\u0000' !in xml)
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(xml.reader())
            parser.nextTag()
            parser.require(XmlPullParser.START_TAG, envelope, "Envelope")
            while (true) {
                val event = parser.next()
                require(event != XmlPullParser.END_DOCUMENT)
                if (event == XmlPullParser.START_TAG && parser.depth == 2 &&
                    parser.namespace == envelope && parser.name == "Body") break
            }
            require(parser.nextTag() == XmlPullParser.START_TAG)
            if (parser.namespace != service) throw Fault(401, "Invalid Action")
            val action = parser.name
            val args = mutableMapOf<String, String>()
            while (parser.nextTag() == XmlPullParser.START_TAG) {
                val key = parser.name
                args[key] = parser.nextText()
            }
            val values = execute(action, args, peer, publicIp)
            val body = values.entries.joinToString("") { (k, v) ->
                "<$k>" + android.text.TextUtils.htmlEncode(v.toString()) + "</$k>"
            }
            "<u:${action}Response xmlns:u=\"$service\">$body</u:${action}Response>"
        } catch (e: Exception) {
            status = 500
            val fault = e as? Fault ?: Fault(402, "Invalid Args")
            "<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>" +
                "<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">" +
                "<errorCode>${fault.code}</errorCode><errorDescription>${fault.reason}</errorDescription>" +
                "</UPnPError></detail></s:Fault>"
        }
        return JSONObject().put("status", status).put("body",
            "<s:Envelope xmlns:s=\"$envelope\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body>$result</s:Body></s:Envelope>")
    }

    private fun execute(action: String, args: Map<String, String>, peer: String, publicIp: String): Map<String, Any> {
        when (action) {
            "GetExternalIPAddress" -> return mapOf("NewExternalIPAddress" to publicIp)
            "GetStatusInfo" -> return mapOf("NewConnectionStatus" to "Connected",
                "NewLastConnectionError" to "ERROR_NONE", "NewUptime" to (System.nanoTime() - started) / 1_000_000_000L)
            "GetNATRSIPStatus" -> return mapOf("NewRSIPAvailable" to 0, "NewNATEnabled" to 1)
            "GetConnectionTypeInfo" -> return mapOf("NewConnectionType" to "IP_Routed",
                "NewPossibleConnectionTypes" to "IP_Routed")
            "GetGenericPortMappingEntry", "GetSpecificPortMappingEntry", "AddPortMapping", "DeletePortMapping" -> Unit
            else -> throw Fault(401, "Invalid Action")
        }
        if (!args["NewRemoteHost"].isNullOrEmpty()) throw Fault(726, "RemoteHostOnlySupportsWildcard")
        fun request(op: String) = JSONObject().put("ip", peer).put("op", op)
        fun rules() = mapping(request("list")).getJSONArray("rules")
        val output = mutableMapOf<String, Any>()
        val entry = if (action == "GetGenericPortMappingEntry") {
            val row = rules().optJSONObject(args.getValue("NewPortMappingIndex").toInt())
                ?: throw Fault(713, "SpecifiedArrayIndexInvalid")
            output["NewRemoteHost"] = ""
            output["NewExternalPort"] = row.getInt("external")
            output["NewProtocol"] = if (row.getInt("protocol") == 6) "TCP" else "UDP"
            row
        } else {
            val proto = mapOf("TCP" to 6, "UDP" to 17).getValue(args.getValue("NewProtocol"))
            val port = args.getValue("NewExternalPort").toInt()
            if (port !in 1..65535) throw Fault(716, "WildCardNotPermittedInExtPort")
            fun rule(op: String) = request(op).put("protocol", proto).put("external", port)
            if (action == "AddPortMapping") {
                require(args["NewInternalClient"] == peer && args.getValue("NewEnabled").lowercase() in setOf("1","true","yes"))
                val q = rule("add").put("internal",args.getValue("NewInternalPort").toInt())
                    .put("seconds",args.getValue("NewLeaseDuration").toLong())
                if (!mapping(q).getBoolean("ok")) throw Fault(718, "ConflictInMappingEntry")
                return emptyMap()
            }
            if (action == "DeletePortMapping") {
                if (!mapping(rule("remove")).getBoolean("ok")) throw Fault(714, "NoSuchEntryInArray")
                return emptyMap()
            }
            val list = rules()
            (0 until list.length()).map { list.getJSONObject(it) }.firstOrNull {
                it.getInt("protocol") == proto && it.getInt("external") == port
            } ?: throw Fault(714, "NoSuchEntryInArray")
        }
        return output + mapOf("NewInternalClient" to peer, "NewInternalPort" to entry.getInt("internal"),
            "NewEnabled" to 1, "NewPortMappingDescription" to "WiFiToolbox", "NewLeaseDuration" to entry.getLong("seconds"))
    }
}
