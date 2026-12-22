package me.bechberger.jfrtofp.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.http.Header;
import io.javalin.http.staticfiles.Location;
import io.javalin.util.JavalinException;
import io.javalin.util.JavalinLogger;
import java.util.AbstractMap;
import me.bechberger.jfrtofp.FileCache;
import me.bechberger.jfrtofp.processor.Config;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;


/**
 * starts a server to launch a given file
 */
public class Server implements Runnable {

    public static final int DEFAULT_PORT = 4243;
    /** System property to override the bind address, default is {@link #DEFAULT_HOST} */
    public static final String HOST_PROPERTY = "jfrtofp.server.host";
    public static final String DEFAULT_HOST = "127.0.0.1";
    private final static long DEFAULT_FILE_CACHE_SIZE = 2_000_000_000;
    private final static Logger LOG = Logger.getLogger("Server");

    public static class FileInfo {
        public final Path file;

        public FileInfo(Path file) {
            this.file = file;
        }
    }

    public static class JFRFileInfo extends FileInfo {
        @Nullable
        private Config config;

        public JFRFileInfo(Path file,
                           @Nullable Config config) {
            super(file);
            this.config = config;
        }
    }

    public static class JSONGZFileInfo extends FileInfo {

        public JSONGZFileInfo(Path file) {
            super(file);
        }
    }

    /**
     * might change if Javalin has problems binding to it
     */
    private int port;

    private final String host;

    private final AtomicBoolean serverStarted = new AtomicBoolean(false);

    private final Map<String, FileInfo> registeredFiles = new HashMap<>();
    private final Map<Path, AbstractMap.SimpleEntry<String, FileInfo>> fileToId = new HashMap<>();
    private final FileCache fileCache;
    private Config config;

    @Nullable
    private final Function<ClassLocation, String> fileGetter;
    @Nullable
    private final Consumer<NavigationDestination> navigate;

    private final boolean verbose;

    private volatile Javalin app;

    public static int findPort() {
        if (isPortUsable(DEFAULT_PORT)) {
            return DEFAULT_PORT;
        }
        return findNewPort();
    }

    public Server(@Nullable Function<ClassLocation, String> fileGetter,
                  @Nullable Consumer<NavigationDestination> navigate) {
        this(-1, DEFAULT_FILE_CACHE_SIZE, new Config(), fileGetter, navigate, false);
    }

    public Server(int port, long fileCacheSize, Config config, boolean verbose) {
        this(port, fileCacheSize, config, null, null, verbose);
    }

    /**
     * port == -1: choose new, fileCacheSize == -1: default
     */
    public Server(int port, long fileCacheSize, Config config,
                  @Nullable Function<ClassLocation, String> fileGetter,
                  @Nullable Consumer<NavigationDestination> navigate, boolean verbose) {
        this(null, port, fileCacheSize, config, fileGetter, navigate, verbose);
    }

    /**
     * host == null: use system property {@value #HOST_PROPERTY}, default {@value #DEFAULT_HOST} (loopback only)
     */
    public Server(@Nullable String host, int port, long fileCacheSize, Config config,
                  @Nullable Function<ClassLocation, String> fileGetter,
                  @Nullable Consumer<NavigationDestination> navigate, boolean verbose) {
        this.host = host != null ? host : System.getProperty(HOST_PROPERTY, DEFAULT_HOST);
        long size = fileCacheSize != -1 ? fileCacheSize : DEFAULT_FILE_CACHE_SIZE;
        this.fileCache = new FileCache(null, size, ".json.gz");
        this.config = config;
        this.port = port == -1 ? findPort() : port;
        this.fileGetter = fileGetter;
        this.navigate = navigate;
        this.verbose = verbose;
        LOG.setLevel(verbose ? Level.INFO : Level.WARNING);
        if (!verbose) {
            JavalinLogger.enabled = false;
        }
    }

    public int getPort() {
        return app.port();
    }

    void modfiyConfig(Config config) {
        if (navigate != null || fileGetter != null) {
            config.setSourceUrl("http://localhost:" + port + "/ide");
        } else {
            config.setSourceUrl(null);
        }
    }

    private static AbstractMap.SimpleEntry<String, String> splitPathIntoPkgAndClass(String matchedPath, String path) {
        var fullyQualified = path.substring(matchedPath.length());
        var parts = Arrays.asList(fullyQualified.split("[.]"));
        var pkg = parts.stream().limit(parts.size() - 2).collect(Collectors.joining("."));
        var klass = parts.get(parts.size() - 2);
        return new AbstractMap.SimpleEntry<>(pkg, klass);
    }

    private void startServer() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (fileCache != null) {
                fileCache.close();
            }
        }));
        var classLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(Javalin.class.getClassLoader());
        modfiyConfig(config);
        var app = Javalin.create(config -> {
            config.jetty.host = host;
            config.jetty.port = port;
            var fpResourceFolder = Path.of("src/main/resources/fp");
            if (Files.exists(fpResourceFolder)) {
                config.staticFiles.add(staticFiles -> {
                    staticFiles.directory = fpResourceFolder.toAbsolutePath().toString();
                    staticFiles.location = Location.EXTERNAL;
                });
            } else {
                config.staticFiles.add(staticFiles -> {
                    staticFiles.directory = "/fp";
                    staticFiles.location = Location.CLASSPATH;
                });
            }
            // only the server's own origin (and the configured profiler origin, if any) may read responses
            config.bundledPlugins.enableCors(cors -> cors.addRule(it -> {
                var origins = allowedOrigins();
                it.allowHost(origins.get(0), origins.subList(1, origins.size()).toArray(new String[0]));
            }));
            config.spaRoot.addFile("/", "/fp/index.html");
            config.routes.get("/files/{name}.json.gz", ctx -> {
                var name = ctx.pathParam("name");
                var requestedFile = registeredFiles.get(name);
                if (requestedFile == null) {
                    var resolved = resolveInServedDirectory(name + ".json.gz");
                    requestedFile = resolved == null ? null : new JSONGZFileInfo(resolved);
                }
                if (requestedFile == null || Files.notExists(requestedFile.file)) {
                    ctx.status(404).result("Not found");
                    return;
                }
                try {
                    if (requestedFile instanceof JFRFileInfo) {
                        var jfrFile = (JFRFileInfo) requestedFile;
                        var cfg = jfrFile.config != null ? jfrFile.config : this.config;
                        modfiyConfig(cfg);
                        LOG.info("Processing " + jfrFile.file.toFile());
                        ctx.result(Files.newInputStream(getPath(jfrFile, cfg)));
                    } else {
                        ctx.result(Files.newInputStream(requestedFile.file));
                    }
                } catch (IOException e) {
                    e.printStackTrace();
                }
                ctx.res().setHeader(Header.CONTENT_TYPE, "application/json");
                ctx.res().setHeader(Header.CONTENT_ENCODING, "gzip");
            });
            if (navigate != null) {
                config.routes.post("/ide/*", ctx -> {
                    var pkgAndClass = splitPathIntoPkgAndClass("/ide/", ctx.path());
                    ObjectMapper objectMapper = new ObjectMapper();
                    JsonNode jsonNode = objectMapper.readTree(ctx.body());
                    var destination = new NavigationDestination(pkgAndClass.getKey(), pkgAndClass.getValue(),
                            jsonNode.get("method").asText().split("[.]", 2)[1], jsonNode.get("line").asInt(-1));
                    LOG.info("Navigating to " + destination);
                    navigate.accept(destination);
                    ctx.result("ok");
                });
            }
            if (fileGetter != null) {
                config.routes.get("/ide/*", ctx -> {
                    var pkgAndClass = splitPathIntoPkgAndClass("/ide/", ctx.path());
                    var destination = new ClassLocation(pkgAndClass.getKey(), pkgAndClass.getValue());
                    LOG.info("Getting file " + destination);
                    var result = fileGetter.apply(destination);
                    ctx.result(result);
                });
            }
            config.routes.get("/show/{name}", ctx -> {
                var targetUrl = getFirefoxProfilerURL(ctx.pathParam("name"));
                System.out.println("Redirecting to " + targetUrl);
                ctx.redirect(targetUrl);
            });
        });
        app.start();
        this.app = app;
        port = app.port();
        serverStarted.set(true);
        Thread.currentThread().setContextClassLoader(classLoader);
        try {
            Thread.sleep(Long.MAX_VALUE);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    /** origins that may read responses cross-origin */
    List<String> allowedOrigins() {
        var origins = new ArrayList<String>();
        for (var h : new String[]{"localhost", "127.0.0.1", host}) {
            var o = "http://" + (h.contains(":") ? "[" + h + "]" : h) + ":" + port;
            if (!origins.contains(o)) {
                origins.add(o);
            }
        }
        var base = System.getProperty("firefox.profiler.base.url");
        if (base != null) {
            try {
                var u = java.net.URI.create(base);
                if (u.getScheme() != null && u.getHost() != null) {
                    var o = u.getScheme() + "://" + u.getHost() + (u.getPort() != -1 ? ":" + u.getPort() : "");
                    if (!origins.contains(o)) {
                        origins.add(o);
                    }
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        return origins;
    }

    /**
     * Resolve a requested file name against the served directory (the working directory).
     *
     * @return null if the name is absolute, contains separators, "..", NUL or otherwise escapes the directory
     */
    @Nullable
    static Path resolveInServedDirectory(String name) {
        if (name.isEmpty() || name.indexOf('\0') != -1 || name.contains("/") || name.contains("\\")
                || name.contains("..")) {
            return null;
        }
        try {
            var base = Path.of("").toAbsolutePath().normalize();
            var resolved = base.resolve(name).normalize();
            if (!resolved.startsWith(base) || !base.equals(resolved.getParent())) {
                return null;
            }
            if (Files.exists(resolved) && !resolved.toRealPath().startsWith(base.toRealPath())) {
                return null; // symlink pointing outside
            }
            return resolved;
        } catch (IOException | InvalidPathException e) {
            return null;
        }
    }

    @NotNull
    private Path getPath(JFRFileInfo jfrFile, Config config) {
        try {
            return fileCache.get(jfrFile.file, config);
        } catch (Throwable e) {
            var errorFile = jfrFile.file.toAbsolutePath().getParent().resolve("err_" + jfrFile.file.getFileName());
            var errorMessageFile = errorFile.resolveSibling(errorFile.getFileName() + ".txt");
            LOG.warning("Error processing " + jfrFile.file + ": " + e.getMessage());
            try {
                Files.copy(jfrFile.file, errorFile);
                Files.writeString(errorMessageFile, e.getMessage() + "\n" +
                        Arrays.stream(e.getStackTrace()).map(StackTraceElement::toString)
                                .collect(Collectors.joining("\n")));
            } catch (IOException ignored) {
            }
            throw new RuntimeException(e);
        }
    }

    @Override
    public void run() {
        try {
            startServer();
        } catch (JavalinException ex) {
            this.port = -1;
            startServer();
        }
    }

    String getJSONURL(String name) {
        return String.format("http://localhost:%d/files/%s.json.gz", getPort(),
                URLEncoder.encode(name, Charset.defaultCharset()));
    }

    private String getFirefoxProfilerBaseURL() {
        return System.getProperty("firefox.profiler.base.url",
                "http://localhost:" + getPort());
    }

    String getFirefoxProfilerURL(String name) {
        return String.format("%s/from-url/%s/", getFirefoxProfilerBaseURL(),
                URLEncoder.encode(getJSONURL(name), Charset.defaultCharset()));
    }

    /**
     * Supports .json.gz, .jfr, and .cjfr files
     */
    public String getFirefoxProfilerURLAndRegister(Path file) {
        return getFirefoxProfilerURL(registerFile(file, null));
    }

    public static int findNewPort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static boolean isPortUsable(int port) {
        try (var socket = new ServerSocket(port)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Supports .json.gz and .jfr files
     */
    String registerFile(Path file,
                        @Nullable Config config) {
        if (fileToId.containsKey(file)) {
            var p = fileToId.get(file);
            var id = p.getKey();
            var info = p.getValue();
            if (info instanceof JFRFileInfo) {
                ((JFRFileInfo) info).config = config;
            }
            return id;
        }
        var name = file.getFileName().toString();
        String end;
        if (name.endsWith(".jfr")) {
            name = name.substring(0, name.length() - 4);
            end = ".jfr";
        } else if (name.endsWith(".cjfr")) {
            name = name.substring(0, name.length() - 5);
            end = ".cjfr";
        } else if (name.endsWith(".json.gz")) {
            name = name.substring(0, name.length() - 8);
            end = ".json.gz";
        } else {
            throw new IllegalArgumentException("File must end with .jfr, .cjfr, or .json.gz");
        }
        var i = 0;
        var newName = name;
        while (registeredFiles.containsKey(newName)) {
            newName = name + "_" + i;
            i++;
        }
        if (end.equals(".jfr") || end.equals(".cjfr")) {
            registeredFiles.put(newName, new JFRFileInfo(file, config));
        } else {
            registeredFiles.put(newName, new JSONGZFileInfo(file));
        }
        fileToId.put(file, new AbstractMap.SimpleEntry<>(newName, registeredFiles.get(newName)));
        return newName;
    }

    public void setCacheSize(long newSize) {
        fileCache.setMaxSize(newSize);
    }

    public long getCacheSize() {
        return fileCache.getMaxSize();
    }

    public void setConfig(Config config) {
        this.config = config;
    }

    private static Server instance;

    private static Thread thread;

    public static synchronized Server getInstance(int port, long fileCacheSize, @Nullable Config config,
                                                  @Nullable Function<ClassLocation, String> fileGetter,
                                                  @Nullable Consumer<NavigationDestination> navigate,
                                                  boolean verbose) {
        if (instance == null) {
            instance = new Server(null, port, fileCacheSize, config == null ? new Config() : config, fileGetter,
                    navigate, verbose);
            thread = new Thread(instance);
            thread.start();
            while (!instance.serverStarted.get()) ; // should be a really short wait
        } else {
            if (fileCacheSize != -1) {
                instance.setCacheSize(fileCacheSize);
            }
            if (config != null) {
                instance.setConfig(config);
            }
        }
        return instance;
    }

    public static Server getInstance(@Nullable Config config, @Nullable Function<ClassLocation, String> fileGetter,
                                     @Nullable Consumer<NavigationDestination> navigate) {
        return getInstance(-1, -1, config, fileGetter, navigate, false);
    }

    /**
     * Supports .json.gz, .jfr, and .cjfr files
     */
    public static synchronized String startIfNeededAndGetUrl(Path file,
                                                             @Nullable Config config,
                                                             @Nullable Function<ClassLocation, String> fileGetter,
                                                             @Nullable Consumer<NavigationDestination> navigate) {
        return getInstance(config, fileGetter, navigate).getFirefoxProfilerURLAndRegister(file);
    }

    /**
     * Supports .json.gz and .jfr files
     */
    public static synchronized String startIfNeededAndGetUrl(int port, Path file,
                                                             @Nullable Config config,
                                                             @Nullable Function<ClassLocation, String> fileGetter,
                                                             @Nullable Consumer<NavigationDestination> navigate,
                                                             boolean verbose) {
        return getInstance(port, -1, config, fileGetter, navigate, verbose).getFirefoxProfilerURLAndRegister(file);
    }
}
