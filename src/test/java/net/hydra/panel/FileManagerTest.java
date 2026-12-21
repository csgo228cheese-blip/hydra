package net.hydra.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import net.hydra.core.Permission;
import net.hydra.core.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The file manager over HTTP: the shapes the interface reads, the signed links a browser opens
 * without a session, and the paths that must not work.
 */
class FileManagerTest {

    private PanelTestKit panel;

    @AfterEach
    void stop() {
        if (panel != null) {
            panel.close();
            panel = null;
        }
    }

    private PanelTestKit start(Path root) throws Exception {
        return PanelTestKit.start(root, (instance, directory) -> {
            throw new java.io.IOException("no processes in this test");
        });
    }

    @Test
    void theRootListingLooksLikeTheInterfacesFileList(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path server = panel.core().instanceDirectory("survival");
        Files.createDirectories(server.resolve("plugins"));
        Files.writeString(server.resolve("server.properties"), "motd=hi");
        panel.loginAsOwner();

        HttpResponse<String> response = panel.get("/api/client/servers/survival/files/list?directory=%2F");

        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = panel.json(response);
        assertEquals("list", body.get("object").getAsString());
        JsonObject plugins = body.getAsJsonArray("data").get(0).getAsJsonObject();
        assertEquals("file_object", plugins.get("object").getAsString());
        JsonObject attributes = plugins.getAsJsonObject("attributes");
        assertEquals("plugins", attributes.get("name").getAsString());
        assertFalse(attributes.get("is_file").getAsBoolean());
        assertEquals("inode/directory", attributes.get("mimetype").getAsString());
        assertTrue(attributes.get("mode").getAsString().startsWith("d"));
        assertTrue(attributes.has("created_at"));
        assertTrue(attributes.has("modified_at"));
    }

    @Test
    void contentsAreServedAsPlainTextAndEditsAreSaved(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path file = panel.core().instanceDirectory("survival").resolve("server.properties");
        Files.writeString(file, "motd=old");
        panel.loginAsOwner();

        HttpResponse<String> read = panel.get("/api/client/servers/survival/files/contents?file=%2Fserver.properties");
        assertEquals(200, read.statusCode());
        assertTrue(read.headers().firstValue("Content-Type").orElse("").contains("text/plain"));
        assertEquals("motd=old", read.body());

        HttpResponse<String> write = panel.post("/api/client/servers/survival/files/write?file=%2Fserver.properties",
                "motd=new");
        assertEquals(204, write.statusCode(), write.body());

        assertEquals("motd=new", Files.readString(file));
    }

    /**
     * The editor sends UTF-8 with a plain {@code text/plain} header; the core has to read it as UTF-8.
     *
     * <p>Reading it through the servlet's default charset (ISO-8859-1 for text without a charset) and writing
     * the result back as UTF-8 doubled every non-ASCII character - "Привет" was saved as "ÐŸÑ€Ð¸Ð²ÐµÑ‚".
     */
    @Test
    void textTheEditorSendsIsStoredAsUtf8(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        Path file = panel.core().instanceDirectory("survival").resolve("motd.txt");

        HttpResponse<String> write = panel.send("POST",
                "/api/client/servers/survival/files/write?file=%2Fmotd.txt", "motd=Привет, мир", "text/plain");

        assertEquals(204, write.statusCode(), write.body());
        assertEquals("motd=Привет, мир", Files.readString(file, StandardCharsets.UTF_8));
        assertEquals("motd=Привет, мир",
                panel.get("/api/client/servers/survival/files/contents?file=%2Fmotd.txt").body(),
                "and the editor gets back what it typed");
    }

    @Test
    void aFileInAnotherCharacterSetIsReadAndSavedInIt(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        Path file = panel.core().instanceDirectory("survival").resolve("server.properties");
        Files.write(file, "motd=Привет".getBytes(Charset.forName("windows-1251")));

        HttpResponse<String> asUtf8 = panel.get(
                "/api/client/servers/survival/files/contents?file=%2Fserver.properties");
        assertEquals(422, asUtf8.statusCode(), "UTF-8 is the default, and these bytes are not UTF-8");
        assertTrue(asUtf8.body().contains("windows-1251"),
                "the refusal names what to choose instead: " + asUtf8.body());

        HttpResponse<String> read = panel.get(
                "/api/client/servers/survival/files/contents?file=%2Fserver.properties&encoding=windows-1251");
        assertEquals(200, read.statusCode(), read.body());
        assertEquals("motd=Привет", read.body());

        HttpResponse<String> write = panel.send("POST",
                "/api/client/servers/survival/files/write?file=%2Fserver.properties&encoding=windows-1251",
                "motd=Пока", "text/plain");
        assertEquals(204, write.statusCode(), write.body());
        assertEquals("motd=Пока",
                new String(Files.readAllBytes(file), Charset.forName("windows-1251")),
                "the file stays in the character set it was written in");
    }

    @Test
    void anUnknownEncodingAndACharacterItCannotHoldAreRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        Path file = panel.core().instanceDirectory("survival").resolve("motd.txt");

        HttpResponse<String> unknown = panel.get(
                "/api/client/servers/survival/files/contents?file=%2Fmotd.txt&encoding=cp1251");
        assertEquals(422, unknown.statusCode(), unknown.body());
        assertTrue(unknown.body().contains("windows-1251"), unknown.body());

        HttpResponse<String> unmappable = panel.send("POST",
                "/api/client/servers/survival/files/write?file=%2Fmotd.txt&encoding=windows-1251",
                "hi \uD83D\uDE00", "text/plain");
        assertEquals(422, unmappable.statusCode(), unmappable.body());
        assertTrue(unmappable.body().contains("cannot store"), unmappable.body());
        assertFalse(Files.exists(file), "nothing is written when a character would be lost");
    }

    @Test
    void aWriteThatWouldNotFitTheDiskLimitIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.core().update(panel.core().instances().get(0).withDiskMb(1));
        panel.loginAsOwner();

        HttpResponse<String> tooBig = panel.post("/api/client/servers/survival/files/write?file=%2Fbig.txt",
                "x".repeat(3 * 1024 * 1024));

        assertNotEquals(204, tooBig.statusCode(), tooBig.body());
        assertTrue(tooBig.body().contains("disk limit"), tooBig.body());
        assertFalse(Files.exists(panel.core().instanceDirectory("survival").resolve("big.txt")),
                "nothing is written when it does not fit");

        HttpResponse<String> fits = panel.post("/api/client/servers/survival/files/write?file=%2Fsmall.txt",
                "x".repeat(512 * 1024));
        assertEquals(204, fits.statusCode(), fits.body());
    }

    @Test
    void anUploadThatWouldNotFitTheDiskLimitIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.core().update(panel.core().instances().get(0).withDiskMb(1));
        panel.loginAsOwner();
        String url = panel.json(panel.get("/api/client/servers/survival/files/upload"))
                .getAsJsonObject("attributes").get("url").getAsString();

        HttpResponse<String> tooBig = panel.upload(url + "&directory=%2F", "files", "big.jar",
                new byte[2 * 1024 * 1024]);

        assertTrue(tooBig.statusCode() >= 400, tooBig.statusCode() + " " + tooBig.body());
        assertTrue(tooBig.body().contains("disk limit"), tooBig.body());
    }

    @Test
    void foldersRenameAndDeleteWork(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path server = panel.core().instanceDirectory("survival");
        Files.writeString(server.resolve("old.txt"), "x");
        panel.loginAsOwner();

        assertEquals(204, panel.post("/api/client/servers/survival/files/create-folder",
                "{\"root\":\"/\",\"name\":\"world\"}").statusCode());
        assertTrue(Files.isDirectory(server.resolve("world")));

        assertEquals(204, panel.put("/api/client/servers/survival/files/rename",
                "{\"root\":\"/\",\"files\":[{\"from\":\"old.txt\",\"to\":\"new.txt\"}]}").statusCode());
        assertTrue(Files.exists(server.resolve("new.txt")));
        assertFalse(Files.exists(server.resolve("old.txt")));

        assertEquals(204, panel.post("/api/client/servers/survival/files/delete",
                "{\"root\":\"/\",\"files\":[\"new.txt\",\"world\"]}").statusCode());
        assertFalse(Files.exists(server.resolve("new.txt")));
        assertFalse(Files.exists(server.resolve("world")));
    }

    @Test
    void archivesRoundTripThroughTheInterface(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path server = panel.core().instanceDirectory("survival");
        Files.createDirectories(server.resolve("world/region"));
        Files.writeString(server.resolve("world/region/r.0.0.mca"), "region");
        panel.loginAsOwner();

        HttpResponse<String> compressed = panel.post("/api/client/servers/survival/files/compress",
                "{\"root\":\"/\",\"files\":[\"world\"]}");
        assertEquals(200, compressed.statusCode(), compressed.body());
        JsonObject archive = panel.json(compressed);
        assertEquals("world.zip", archive.getAsJsonObject("attributes").get("name").getAsString());
        assertEquals("application/zip", archive.getAsJsonObject("attributes").get("mimetype").getAsString());

        assertEquals(204, panel.post("/api/client/servers/survival/files/delete",
                "{\"root\":\"/\",\"files\":[\"world\"]}").statusCode());
        assertEquals(204, panel.post("/api/client/servers/survival/files/decompress",
                "{\"root\":\"/\",\"file\":\"world.zip\"}").statusCode());
        assertEquals("region", Files.readString(server.resolve("world/region/r.0.0.mca")));
    }

    @Test
    void aDownloadLinkDeliversTheFileWithoutASession(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path jar = panel.core().instanceDirectory("survival").resolve("server.jar");
        Files.writeString(jar, "the jar bytes");
        panel.loginAsOwner();

        HttpResponse<String> link = panel.get("/api/client/servers/survival/files/download?file=%2Fserver.jar");
        assertEquals(200, link.statusCode(), link.body());
        String url = panel.json(link).getAsJsonObject("attributes").get("url").getAsString();
        assertTrue(url.startsWith("/api/client/files/download?token="), url);

        // A browser opens this URL with no session and no CSRF header: the token is the credential.
        HttpResponse<byte[]> downloaded = java.net.http.HttpClient.newHttpClient().send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(panel.base() + url)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, downloaded.statusCode());
        assertEquals("the jar bytes", new String(downloaded.body(), StandardCharsets.UTF_8));
        assertTrue(downloaded.headers().firstValue("Content-Disposition").orElse("").contains("server.jar"));
    }

    @Test
    void aDownloadLinkCannotBeReducedToAnotherFile(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path server = panel.core().instanceDirectory("survival");
        Files.writeString(server.resolve("public.txt"), "public");
        panel.loginAsOwner();
        String url = panel.json(panel.get("/api/client/servers/survival/files/download?file=%2Fpublic.txt"))
                .getAsJsonObject("attributes").get("url").getAsString();

        // The path lives in the signed token, so pointing the query at something else changes nothing.
        HttpResponse<byte[]> response = java.net.http.HttpClient.newHttpClient().send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                        panel.base() + url + "&file=%2F..%2F..%2Fetc%2Fpasswd")).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, response.statusCode());
        assertEquals("public", new String(response.body(), StandardCharsets.UTF_8));
    }

    @Test
    void aTamperedDownloadLinkIsRefused(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        String url = panel.json(panel.get("/api/client/servers/survival/files/download?file=%2Fserver.jar"))
                .getAsJsonObject("attributes").get("url").getAsString();
        String tampered = url.replace("token=", "token=x");

        HttpResponse<String> response = panel.get(tampered);

        assertEquals(403, response.statusCode());
    }

    @Test
    void anUploadLinkAcceptsAMultipartPostIntoTheChosenDirectory(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Path plugins = panel.core().instanceDirectory("survival").resolve("plugins");
        Files.createDirectories(plugins);
        panel.loginAsOwner();

        String url = panel.json(panel.get("/api/client/servers/survival/files/upload"))
                .getAsJsonObject("attributes").get("url").getAsString();
        HttpResponse<String> upload = panel.upload(url + "&directory=%2Fplugins", "files", "my-plugin.jar",
                "plugin bytes".getBytes(StandardCharsets.UTF_8));

        assertEquals(204, upload.statusCode(), upload.body());
        assertEquals("plugin bytes", Files.readString(plugins.resolve("my-plugin.jar")));
    }

    @Test
    void anUploadCannotChooseItsOwnPath(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();
        String url = panel.json(panel.get("/api/client/servers/survival/files/upload"))
                .getAsJsonObject("attributes").get("url").getAsString();

        HttpResponse<String> upload = panel.upload(url + "&directory=%2F%2E%2E%2F..", "files", "escape.jar",
                "x".getBytes(StandardCharsets.UTF_8));

        assertEquals(400, upload.statusCode(), upload.body());
        assertFalse(Files.exists(root.resolve("escape.jar")));
    }

    @Test
    void aPathOutsideTheServerIsRefusedOverHttp(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        panel.loginAsOwner();

        for (String hostile : new String[]{"%2F..%2F..", "%2F..", ".."}) {
            HttpResponse<String> response = panel.get(
                    "/api/client/servers/survival/files/list?directory=" + hostile);
            assertEquals(400, response.statusCode(), "must refuse " + hostile + ": " + response.body());
        }
    }

    @Test
    void aUserWhoMayReadFilesCannotWriteThem(@TempDir Path root) throws Exception {
        panel = start(root);
        panel.createServer("survival");
        Files.writeString(panel.core().instanceDirectory("survival").resolve("a.txt"), "readable");
        UserStore.User bob = panel.users().create("bob", "another long password", UserStore.Role.USER);
        panel.grants().grant(bob.id(), "survival", Set.of(Permission.FILES_READ));
        panel.login("bob", "another long password");

        assertEquals(200, panel.get("/api/client/servers/survival/files/list?directory=%2F").statusCode());
        assertEquals(403, panel.post("/api/client/servers/survival/files/write?file=%2Fa.txt", "overwritten")
                .statusCode());
        assertEquals(403, panel.post("/api/client/servers/survival/files/delete",
                "{\"root\":\"/\",\"files\":[\"a.txt\"]}").statusCode());
        assertEquals("readable",
                Files.readString(panel.core().instanceDirectory("survival").resolve("a.txt")));
    }
}