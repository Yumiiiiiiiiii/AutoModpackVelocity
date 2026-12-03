package pl.skidam.automodpack_velocity.utils;

import pl.skidam.automodpack_velocity.Constants;

import java.util.List;
import java.util.Locale;

public class VelocityHelper {
    /**
     * Given a hostname, determine the list of backend servers Velocity will attempt to connect them to, in order.
     * <a href="https://github.com/PaperMC/Velocity/blob/dev/3.0.0/proxy/src/main/java/com/velocitypowered/proxy/connection/util/ServerListPingHandler.java#L174">...</a>
     */
    public static List<String> getServersToTry(String hostname) {
        var configuration = Constants.proxyServer.getConfiguration();
        return List.copyOf(configuration.getForcedHosts()
                .getOrDefault(normalizeHost(hostname), configuration.getAttemptConnectionOrder()));
    }

    public static String normalizeHost(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".")) {
            return normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    public static String advertisedHost(String virtualHost, String configuredHost) {
        String host = normalizeHost(virtualHost);
        if (configuredHost == null || configuredHost.isBlank()
                || Constants.proxyServer.getConfiguration().getForcedHosts().containsKey(host)
                || !getServersToTry(host).equals(getServersToTry(configuredHost))) {
            return host;
        }
        return normalizeHost(configuredHost);
    }
}
