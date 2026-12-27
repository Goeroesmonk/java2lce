package io.github.goeroesmonk.java2lceupdater;

import net.raphimc.viaproxy.plugins.ViaProxyPlugin;
import net.raphimc.viaproxy.util.logging.Logger;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipFile;

/**
 * Keeps plugins/java2lce*.jar equal to the latest GitHub build, then restarts ViaProxy so it is used.
 */
public class UpdaterPlugin extends ViaProxyPlugin {

    private static final String DEFAULT_URL = "https://github.com/Goeroesmonk/java2lce/releases/download/latest/java2lce.jar";

    private String url = DEFAULT_URL;
    private int minutes = 10;
    private String restart = "relaunch";

    @Override
    public void onEnable() {
        readConfig();
        final Thread t = new Thread(this::run, "java2lce-updater");
        t.setDaemon(true);
        t.start();
    }

    private void run() {
        try {
            Thread.sleep(5_000); // let ViaProxy finish starting
            while (true) {
                try {
                    if (update()) {
                        restart();
                        return;
                    }
                } catch (IOException e) {
                    Logger.LOGGER.warn("[java2lce-updater] could not update: " + e);
                }
                if (this.minutes <= 0) return;
                Thread.sleep(Duration.ofMinutes(this.minutes).toMillis());
            }
        } catch (InterruptedException ignored) {
        }
    }

    /** Downloads the latest build; true if it differs from the installed jar (which is then replaced). */
    private boolean update() throws IOException, InterruptedException {
        final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10)).build();
        final HttpResponse<byte[]> res = http.send(HttpRequest.newBuilder(URI.create(this.url)).timeout(Duration.ofSeconds(60))
                .header("User-Agent", "java2lce-updater").build(), HttpResponse.BodyHandlers.ofByteArray());
        if (res.statusCode() != 200) throw new IOException("HTTP " + res.statusCode() + " for " + this.url);

        final Path plugins = this.getDataFolder().getAbsoluteFile().getParentFile().toPath();
        final File[] found = plugins.toFile().listFiles((dir, name) ->
                name.startsWith("java2lce") && !name.startsWith("java2lce-updater") && name.endsWith(".jar"));
        if (found != null && found.length > 1) throw new IOException("more than one java2lce jar in " + plugins);
        final Path target = found == null || found.length == 0 ? plugins.resolve("java2lce.jar") : found[0].toPath();
        if (Files.exists(target) && Arrays.equals(Files.readAllBytes(target), res.body())) return false;

        final Path tmp = plugins.resolve("java2lce.download");
        Files.write(tmp, res.body());
        try (ZipFile zip = new ZipFile(tmp.toFile())) {
            if (zip.getEntry("io/github/goeroesmonk/java2lce/LcePlugin.class") == null) {
                throw new IOException("the download is not the java2lce plugin");
            }
        }
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.FileSystemException e) {
            Files.deleteIfExists(tmp);
            throw new IOException("cannot replace " + target.getFileName() + " while it is in use (Windows locks loaded jars)", e);
        }
        Logger.LOGGER.info("[java2lce-updater] updated " + target.getFileName());
        return true;
    }

    private void restart() {
        if (this.restart.equals("relaunch")) {
            final ProcessHandle.Info info = ProcessHandle.current().info();
            if (info.command().isPresent() && info.arguments().isPresent()) {
                final List<String> command = new ArrayList<>();
                command.add(info.command().get());
                command.addAll(Arrays.asList(info.arguments().get()));
                // Started from a shutdown hook, so the new ViaProxy comes up as this one lets go of its ports
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try {
                        new ProcessBuilder(command).inheritIO().start();
                    } catch (IOException e) {
                        Logger.LOGGER.error("[java2lce-updater] could not relaunch", e);
                    }
                }));
            } else {
                Logger.LOGGER.warn("[java2lce-updater] the command line is unknown here: restart ViaProxy yourself");
                return;
            }
        }
        Logger.LOGGER.info("[java2lce-updater] restarting ViaProxy");
        System.exit(0);
    }

    private void readConfig() {
        final Path yml = this.getDataFolder().toPath().resolve("config.yml");
        try {
            if (!Files.exists(yml)) {
                Files.createDirectories(yml.getParent());
                Files.writeString(yml, "# Where the newest java2lce jar is downloaded from.\n"
                        + "url: \"" + DEFAULT_URL + "\"\n\n"
                        + "# Check again every this many minutes (0 = only at startup). An update restarts ViaProxy and drops players.\n"
                        + "check-minutes: \"10\"\n\n"
                        + "# relaunch = ViaProxy starts itself again. exit = only stop (use this under systemd or Docker with auto restart).\n"
                        + "restart: \"relaunch\"\n");
                return;
            }
            for (String line : Files.readAllLines(yml, StandardCharsets.UTF_8)) {
                final int colon = line.indexOf(':');
                if (line.startsWith("#") || colon <= 0) continue;
                final String key = line.substring(0, colon).strip();
                final String value = line.substring(colon + 1).strip().replace("\"", "");
                if (key.equals("url") && value.startsWith("https://")) this.url = value;
                if (key.equals("check-minutes")) this.minutes = Integer.parseInt(value);
                if (key.equals("restart")) this.restart = value;
            }
        } catch (IOException | NumberFormatException e) {
            Logger.LOGGER.warn("[java2lce-updater] could not read " + yml + ": " + e);
        }
    }

}
