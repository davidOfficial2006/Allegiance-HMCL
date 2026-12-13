// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.modpack.curse;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jackhuang.hmcl.util.io.NetworkUtils;

import java.io.IOException;
import java.net.URI;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.zip.ZipFile;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.security.KeyStore;
import java.security.GeneralSecurityException;

/// Resolves and downloads exact manifest IDs via CurseForge's public website download links.
/// No API key or guessed CDN link is used; the official HTTPS response authorizes the file URL.
@NotNullByDefault
final class CurseForgeWebsiteDownload {
    /// Limit concurrent website requests and downloads.
    private static final Semaphore REQUESTS = new Semaphore(6);

    /// Accepted official file CDN hosts.
    private static final Set<String> CDN = Set.of("edge.forgecdn.net", "mediafilez.forgecdn.net", "media.forgecdn.net");

    /// Use the same trusted Windows roots as native browsers; other platforms retain Java's default trust.
    private static final @Nullable SSLSocketFactory WINDOWS_TLS = windowsTLS();

    /// Builds a normal TLS context from the OS trust store without disabling certificate or hostname checks.
    private static @Nullable SSLSocketFactory windowsTLS() {
        if (!System.getProperty("os.name", "").startsWith("Windows")) return null;
        try {
            KeyStore roots = KeyStore.getInstance("Windows-ROOT");
            roots.load(null, null);
            var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(roots);
            var context = SSLContext.getInstance("TLS");
            context.init(null, factory.getTrustManagers(), null);
            return context.getSocketFactory();
        } catch (GeneralSecurityException | IOException e) {
            return null; // The default Java TLS trust remains available.
        }
    }

    /// Stable public website URL, without expiring CDN query parameters.
    static String url(CurseManifestFile file) {
        return "https://www.curseforge.com/api/v1/mods/" + file.projectID() + "/files/" + file.fileID() + "/download";
    }

    /// Checks that the official CDN response identifies this exact file, and returns a safe file name.
    static String filename(URI uri, int fileId) throws IOException {
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || !CDN.contains(uri.getHost()) || uri.getUserInfo() != null || uri.getPort() != -1)
            throw new IOException("Unexpected CurseForge download origin");
        String[] parts = uri.getPath().split("/", -1);
        String name;
        try {
            if (parts.length != 5 || !parts[1].equals("files") || Integer.parseInt(parts[2]) != fileId / 1000 || Integer.parseInt(parts[3]) != fileId % 1000)
                throw new IOException("CurseForge redirect does not match requested file ID");
            name = parts[4];
        } catch (NumberFormatException e) {
            throw new IOException("Invalid CurseForge file path", e);
        }
        if (name.isBlank() || name.chars().anyMatch(c -> c < 32 || "<>:\"/\\|?*".indexOf(c) >= 0) || name.endsWith(".") || name.endsWith(" ")
                || !(name.toLowerCase(Locale.ROOT).endsWith(".jar") || name.toLowerCase(Locale.ROOT).endsWith(".zip")))
            throw new IOException("Invalid CurseForge filename");
        return name;
    }

    /// Opens an official public endpoint and follows only validated HTTPS CDN redirects.
    private static HttpURLConnection open(CurseManifestFile file, String method) throws IOException {
        URI uri = URI.create(url(file));
        for (int i = 0; i < 5; i++) {
            HttpURLConnection connection = NetworkUtils.createHttpConnection(uri.toString());
            if (WINDOWS_TLS != null && connection instanceof HttpsURLConnection https) https.setSSLSocketFactory(WINDOWS_TLS);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod(method);
            int status;
            try { status = connection.getResponseCode(); }
            catch (IOException e) { connection.disconnect(); throw new IOException("CurseForge public download connection failed", e); }
            if (status == 200 && i > 0) return connection;
            @Nullable String location = connection.getHeaderField("Location");
            connection.disconnect();
            if (status < 300 || status >= 400 || location == null)
                throw new IOException("CurseForge public download HTTP " + status + " for file " + file.fileID());
            try { uri = uri.resolve(location); }
            catch (IllegalArgumentException e) { throw new IOException("Invalid CurseForge redirect"); }
            filename(uri, file.fileID());
        }
        throw new IOException("Too many CurseForge download redirects");
    }

    /// Gets the exact filename, retaining the public URL rather than short-lived redirect credentials.
    static CurseManifestFile resolve(CurseManifestFile file) throws IOException {
        REQUESTS.acquireUninterruptibly();
        try {
            HttpURLConnection connection = open(file, "HEAD");
            try {
                return file.withFileName(filename(URI.create(connection.getURL().toString()), file.fileID())).withURL(url(file));
            } finally { connection.disconnect(); }
        } finally { REQUESTS.release(); }
    }

    /// Determines the pack directory using archive structure rather than guessing the project type.
    static String category(Path archive, String name) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            for (var entry : java.util.Collections.list(zip.entries())) {
                if (entry.isDirectory()) continue;
                CRC32 crc = new CRC32();
                try (var input = new CheckedInputStream(zip.getInputStream(entry), crc)) {
                    long size = input.transferTo(java.io.OutputStream.nullOutputStream());
                    if (size != entry.getSize() || crc.getValue() != entry.getCrc())
                        throw new IOException("CurseForge archive entry checksum mismatch");
                }
            }
            if (name.toLowerCase(Locale.ROOT).endsWith(".jar")) return "mods";
            if (zip.stream().anyMatch(entry -> entry.getName().startsWith("shaders/"))) return "shaderpacks";
            if (zip.getEntry("pack.mcmeta") != null) return "resourcepacks";
            throw new IOException("Unrecognized CurseForge ZIP archive type: " + name);
        }
    }

    /// Downloads and validates a public file to staging, then installs it in the correct local directory.
    static void download(CurseManifestFile file, Path root) throws IOException, InterruptedException {
        String name = java.util.Objects.requireNonNull(file.fileName());
        REQUESTS.acquire();
        try {
            Path temporary = Files.createTempFile(root, ".curseforge-", ".part");
            try {
                HttpURLConnection connection = open(file, "GET");
                try {
                    if (!name.equals(filename(URI.create(connection.getURL().toString()), file.fileID())))
                        throw new IOException("CurseForge filename changed between metadata and download");
                    long size = connection.getContentLengthLong();
                    if (size <= 0) throw new IOException("Missing CurseForge file length");
                    try (var input = connection.getInputStream()) {
                        Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (Files.size(temporary) != size) throw new IOException("CurseForge file length mismatch");
                } finally { connection.disconnect(); }
                String category = category(temporary, name);
                var integrity = file.getIntegrityCheck();
                if (integrity != null) {
                    // Keep any known manifest checksum; do not manufacture a checksum for a website response.
                    try {
                        var md = java.security.MessageDigest.getInstance(integrity.algorithm());
                        try (var input = new java.security.DigestInputStream(Files.newInputStream(temporary), md)) {
                            input.transferTo(java.io.OutputStream.nullOutputStream());
                        }
                        if (!java.util.HexFormat.of().formatHex(md.digest()).equalsIgnoreCase(integrity.checksum()))
                            throw new IOException("CurseForge checksum mismatch");
                    } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
                }
                Path directory = root.resolve(category);
                Files.createDirectories(directory);
                Files.move(temporary, directory.resolve(name));
            } finally { Files.deleteIfExists(temporary); }
        } finally { REQUESTS.release(); }
    }
}
