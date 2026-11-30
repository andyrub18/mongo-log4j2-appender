package io.github.andyrub18

import com.mongodb.spi.dns.DnsClient
import com.mongodb.spi.dns.DnsClientProvider
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The DNS client the driver uses in tests whenever it isn't handed one: registered in
 * META-INF/services/com.mongodb.spi.dns.DnsClientProvider. It answers every query with no records and
 * remembers the names queried, so a test can check that nothing looked a name up. Tests that connect use
 * mongodb:// strings, which need no DNS queries of this kind.
 */
class RecordingDnsClientProvider : DnsClientProvider {
    override fun create(): DnsClient = DnsClient { name, _ ->
        queried += name
        emptyList()
    }

    companion object {
        val queried: MutableList<String> = CopyOnWriteArrayList()
    }
}
