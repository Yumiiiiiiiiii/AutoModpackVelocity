package pl.skidam.automodpack_velocity.cache;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static pl.skidam.automodpack_velocity.Constants.debug;
import static pl.skidam.automodpack_velocity.Constants.logger;
import static pl.skidam.automodpack_velocity.utils.VelocityHelper.normalizeHost;

/**
 * Maps the configured Minecraft server address to the port learned during login.
 *
 * <p>The cache is persisted as a simple JSON object so it survives proxy restarts.
 * Entries are populated lazily by {@link pl.skidam.automodpack_velocity.proxy.handler.AutoModpackDataHandler}
 * whenever a player logs in and the backend sends its {@code DataPacket}.
 */
public class BackendPortCache implements AutoCloseable {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Type MAP_TYPE = new TypeToken<ConcurrentHashMap<String, Integer>>() {}.getType();

    private final Path cacheFile;
    private final ConcurrentHashMap<String, Integer> cache;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(task ->
            Thread.ofVirtual().name("automodpack-port-cache").unstarted(task));

    public BackendPortCache(Path cacheFile) {
        this.cacheFile = cacheFile.toAbsolutePath();
        this.cache = load();
    }

    /**
     * Stores (or updates) the AM server port for the given backend address.
     *
     * @param address backend Minecraft server
     * @param amPort  the AutoModpack NettyServer port reported by that backend
     */
    public synchronized void put(InetSocketAddress address, int amPort) {
        if (!validPort(amPort)) {
            throw new IllegalArgumentException("Invalid AutoModpack endpoint port");
        }
        String backendAddress = getBackendAddress(address);

        Integer previous = cache.put(backendAddress, amPort);
        if (previous == null || previous != amPort) {
            debug("AutoModpack route registered or updated backend={} port={} previous={}",
                    backendAddress, amPort, previous);
            persist();
        }
    }

    /**
     * Returns the cached AM server port for the given backend address,
     * or {@code null} if no entry exists.
     */
    public Integer get(InetSocketAddress address) {
        String backendAddress = getBackendAddress(address);

        return cache.get(backendAddress);
    }

    private String getBackendAddress(InetSocketAddress address) {
        return normalizeHost(address.getHostString()) + ":" + address.getPort();
    }

    public synchronized void invalidate(InetSocketAddress address, int expectedPort) {
        if (cache.remove(getBackendAddress(address), expectedPort)) {
            debug("AutoModpack route removed backend={} port={}", address, expectedPort);
            persist();
        }
    }

    private static boolean validPort(int port) {
        return port == -1 || (port >= 1 && port <= 65535);
    }

    private void persist() {
        if (!writer.isShutdown()) {
            writer.submit(this::save);
        }
    }

    private ConcurrentHashMap<String, Integer> load() {
        try {
            if (Files.isRegularFile(cacheFile)) {
                String json = Files.readString(cacheFile);
                ConcurrentHashMap<String, Integer> map = GSON.fromJson(json, MAP_TYPE);
                if (map != null) {
                    map.entrySet().removeIf(entry -> !validPort(entry.getValue()));
                    logger.debug("[BackendPortCache] Loaded {} entries from {}", map.size(), cacheFile);
                    return map;
                }
            }
        } catch (Exception e) {
            logger.warn("[BackendPortCache] Failed to load cache from {}: {}", cacheFile, e.getMessage());
        }
        return new ConcurrentHashMap<>();
    }

    private void save() {
        try {
            if (!Files.isDirectory(cacheFile.getParent())) {
                Files.createDirectories(cacheFile.getParent());
            }
            Path pending = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
            Files.writeString(pending, GSON.toJson(cache),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(pending, cacheFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(pending, cacheFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            logger.warn("[BackendPortCache] Failed to save cache to {}: {}", cacheFile, e.getMessage());
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            writer.shutdown();
        }
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                writer.shutdownNow();
            }
        } catch (InterruptedException e) {
            writer.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
