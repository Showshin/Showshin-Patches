package app.noam.extension.chesscom.misc;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * IPv4-first DNS ordering with full IPv6 fallback. Prevents 10-50s stalls on networks whose IPv6
 * routes silently blackhole Cloudflare/Lichess traffic while keeping IPv6-only networks working.
 */
public final class Network {
    private static final long DNS_CACHE_TTL_MS = 5 * 60_000L;

    private static final ConcurrentHashMap<String, CachedIpv4> IPV4_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, HostTls> TLS_CACHE = new ConcurrentHashMap<>();

    private Network() {}

    /**
     * Drop-in replacement for OkHttp's Dns.SYSTEM.lookup(hostname) that returns IPv4 addresses
     * ahead of IPv6 while preserving OkHttp's NullPointerException -> UnknownHostException contract.
     */
    public static List<InetAddress> lookup(String hostname) throws UnknownHostException {
        if (hostname == null) throw new UnknownHostException("hostname == null");
        try {
            return preferIpv4(Arrays.asList(InetAddress.getAllByName(hostname)));
        } catch (NullPointerException e) {
            UnknownHostException uhe = new UnknownHostException("Broken system behaviour for dns lookup of " + hostname);
            uhe.initCause(e);
            throw uhe;
        }
    }

    /**
     * Reorders a DNS lookup result so IPv4 addresses are tried before IPv6, preserving relative
     * order and keeping all IPv6 addresses as fallback. Called from OkHttp's Dns.SYSTEM hook.
     */
    public static List<InetAddress> preferIpv4(List<InetAddress> addresses) {
        if (addresses == null || addresses.size() <= 1) return addresses;
        boolean seenV6 = false;
        boolean needsReorder = false;
        for (int i = 0; i < addresses.size(); i++) {
            if (addresses.get(i) instanceof Inet4Address) {
                if (seenV6) {
                    needsReorder = true;
                    break;
                }
            } else {
                seenV6 = true;
            }
        }
        if (!needsReorder) return addresses;
        List<InetAddress> ordered = new ArrayList<>(addresses.size());
        for (int i = 0; i < addresses.size(); i++) {
            InetAddress addr = addresses.get(i);
            if (addr instanceof Inet4Address) ordered.add(addr);
        }
        for (int i = 0; i < addresses.size(); i++) {
            InetAddress addr = addresses.get(i);
            if (!(addr instanceof Inet4Address)) ordered.add(addr);
        }
        return ordered;
    }

    /**
     * Opens an HTTPS connection directly to the host's cached IPv4 address (when available) with
     * full TLS SNI, strict certificate hostname verification, and HTTP keep-alive reuse. Falls
     * back to the original URL untouched on IPv6-only networks or non-HTTPS URLs.
     */
    public static HttpURLConnection openConnection(String spec) throws IOException {
        URL url = new URL(spec);
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            return (HttpURLConnection) url.openConnection();
        }
        String host = url.getHost();
        if (host == null || host.isEmpty() || isIpLiteral(host)) {
            return (HttpURLConnection) url.openConnection();
        }
        String ipv4 = resolveIpv4(host);
        if (ipv4 == null) {
            return (HttpURLConnection) url.openConnection();
        }
        int port = url.getPort();
        URL direct = new URL("https", ipv4, port, url.getFile());
        HttpsURLConnection connection = (HttpsURLConnection) direct.openConnection();
        String hostHeader = (port == -1 || port == 443) ? host : (host + ":" + port);
        connection.setRequestProperty("Host", hostHeader);
        HostTls tls = TLS_CACHE.computeIfAbsent(host, HostTls::new);
        connection.setSSLSocketFactory(tls.socketFactory);
        connection.setHostnameVerifier(tls.hostnameVerifier);
        return connection;
    }

    /** Clears the cached IPv4 for a host after a network error so the next call re-resolves DNS. */
    public static void invalidateHost(String host) {
        if (host != null) IPV4_CACHE.remove(host);
    }

    private static String resolveIpv4(String host) {
        long now = System.currentTimeMillis();
        CachedIpv4 cached = IPV4_CACHE.get(host);
        if (cached != null && now < cached.expiresAt) return cached.address;
        try {
            InetAddress[] all = InetAddress.getAllByName(host);
            for (InetAddress addr : all) {
                if (addr instanceof Inet4Address) {
                    String ip = addr.getHostAddress();
                    IPV4_CACHE.put(host, new CachedIpv4(ip, now + DNS_CACHE_TTL_MS));
                    return ip;
                }
            }
            IPV4_CACHE.put(host, new CachedIpv4(null, now + DNS_CACHE_TTL_MS));
        } catch (Throwable ignored) {
            // Let standard URL.openConnection() surface the lookup error or IPv6 route.
        }
        return null;
    }

    static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) return true;
        int dots = 0;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '.') dots++;
            else if (c < '0' || c > '9') return false;
        }
        return dots == 3;
    }

    private static final class CachedIpv4 {
        final String address;
        final long expiresAt;

        CachedIpv4(String address, long expiresAt) {
            this.address = address;
            this.expiresAt = expiresAt;
        }
    }

    /** Cached per-hostname SNI factory + strict verifier so keep-alive connection pools hit. */
    private static final class HostTls {
        final SSLSocketFactory socketFactory;
        final HostnameVerifier hostnameVerifier;

        HostTls(String host) {
            SSLSocketFactory base = HttpsURLConnection.getDefaultSSLSocketFactory();
            HostnameVerifier baseVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
            this.socketFactory = new SniSocketFactory(base, host);
            this.hostnameVerifier = (ignoredHost, session) -> baseVerifier.verify(host, session);
        }
    }

    private static final class SniSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private final String host;

        SniSocketFactory(SSLSocketFactory delegate, String host) {
            this.delegate = delegate;
            this.host = host;
        }

        private Socket applySni(Socket socket) {
            if (socket instanceof SSLSocket) {
                try {
                    SSLSocket ssl = (SSLSocket) socket;
                    SSLParameters params = ssl.getSSLParameters();
                    params.setServerNames(Collections.singletonList(new SNIHostName(host)));
                    params.setEndpointIdentificationAlgorithm("HTTPS");
                    ssl.setSSLParameters(params);
                } catch (Throwable ignored) {
                    // Older runtime without SNIHostName; peer host passed to delegate still sets SNI.
                }
            }
            return socket;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket(Socket s, String ignoredHost, int port, boolean autoClose) throws IOException {
            return applySni(delegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String ignoredHost, int port) throws IOException {
            return applySni(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String ignoredHost, int port, InetAddress localHost, int localPort) throws IOException {
            return applySni(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress address, int port) throws IOException {
            Socket raw = new Socket(address, port);
            return applySni(delegate.createSocket(raw, host, port, true));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            Socket raw = new Socket(address, port, localAddress, localPort);
            return applySni(delegate.createSocket(raw, host, port, true));
        }
    }
}
