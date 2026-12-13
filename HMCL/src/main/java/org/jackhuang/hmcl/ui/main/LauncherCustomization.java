// SPDX-FileCopyrightText: Copyright (C) 2026 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.ui.main;

import com.google.gson.JsonObject;
import com.jfoenix.controls.JFXButton;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.geometry.Pos;
import javafx.beans.value.ObservableBooleanValue;
import javafx.beans.value.ObservableValue;
import javafx.scene.image.Image;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.scene.paint.Paint;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import org.jackhuang.hmcl.Metadata;
import org.jackhuang.hmcl.sync.LauncherConfigClient;
import org.jackhuang.hmcl.util.i18n.I18n;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.theme.Themes;
import org.jackhuang.hmcl.ui.Controllers;
import org.jackhuang.hmcl.ui.FXUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.jackhuang.hmcl.util.logging.Logger.LOG;

/// Applies signed presentation data without changing saved player preferences.
@NotNullByDefault
public final class LauncherCustomization {
    /// Active verified document, containing only allowlisted fields.
    private static final ReadOnlyObjectWrapper<@Nullable JsonObject> DOCUMENT = new ReadOnlyObjectWrapper<>();
    /// Verified, decoded server wallpaper, applied without writing personal appearance preferences.
    private static final ReadOnlyObjectWrapper<@Nullable Image> NETWORK_BACKGROUND = new ReadOnlyObjectWrapper<>();

    /// Delivery-local key, automatically pinned after the first HTTPS connection validates a publication.
    private static final Path KEY_FILE = Metadata.CURRENT_DIRECTORY.resolve("launcher-config-public-key.txt");
    /// Verified envelope and resource cache, never a game directory.
    private static final Path CACHE = Metadata.HMCL_LOCAL_HOME.resolve("launcher-customization");
    /// Prevents duplicate background fetches from multiple home-page instances.
    private static boolean started;

    /// Utility class.
    private LauncherCustomization() { }

    /// Resolves the administrator-pinned public key from the local delivery or explicit JVM override.
    private static LauncherConfigClient client() throws IOException {
        String key = System.getProperty("hmcl.launcher.config.publicKey", "").strip();
        if (key.isEmpty() && Files.isRegularFile(KEY_FILE) && Files.size(KEY_FILE) < 4096) key = Files.readString(KEY_FILE).strip();
        if (key.isEmpty()) return LauncherConfigClient.bootstrap(CACHE, KEY_FILE);
        return new LauncherConfigClient(CACHE, key);
    }

    /// Reads verified cache immediately, then fetches in the background without delaying game launch.
    private static void start() {
        if (started) return;
        started = true;
        Task.runAsync(() -> {
            LauncherConfigClient client;
            boolean firstBinding = !Files.exists(KEY_FILE) && System.getProperty("hmcl.launcher.config.publicKey", "").isBlank();
            try { client = client(); }
            catch (IOException e) {
                LOG.warning("[Launcher configuration] 首次连接或绑定失败：" + e.getMessage());
                return;
            }
            try {
                JsonObject cached = client.cached();
                FXUtils.runInFX(() -> DOCUMENT.set(cached));
                @Nullable Image wallpaper = loadWallpaper(client, cached, firstBinding);
                FXUtils.runInFX(() -> NETWORK_BACKGROUND.set(wallpaper));
                if (firstBinding) {
                    LOG.info("[Launcher configuration] HTTPS 首次绑定完成，已应用配置第 " + cached.get("revision").getAsLong() + " 版");
                    return;
                }
            } catch (IOException ignored) { }
            try {
                JsonObject document = client.refresh();
                LOG.info("[Launcher configuration] 已应用配置第 " + document.get("revision").getAsLong() + " 版");
                FXUtils.runInFX(() -> DOCUMENT.set(document));
                @Nullable Image wallpaper = loadWallpaper(client, document, true);
                FXUtils.runInFX(() -> NETWORK_BACKGROUND.set(wallpaper));
            } catch (IOException e) {
                LOG.warning("[Launcher configuration] " + e.getMessage());
            }
        }).start();
    }

    /// Installs optional title/announcement bindings while leaving the default title style untouched.
    static void attach(StackPane home, Label title, @Nullable Node originalAnnouncement) {
        VBox box = new VBox(12);
        box.setMaxWidth(570);
        box.setMaxHeight(VBox.USE_PREF_SIZE);
        box.setPickOnBounds(false);
        StackPane.setAlignment(box, Pos.TOP_LEFT);
        home.getChildren().add(box);
        Runnable render = () -> {
            @Nullable JsonObject document = DOCUMENT.get();
            box.getChildren().clear();
            title.textProperty().unbind();
            title.textFillProperty().unbind();
            title.textProperty().bind(Controllers.launcherTitleProperty());
            title.textFillProperty().bind(Themes.titleFillProperty());
            title.setStyle("");
            title.setGraphic(null);
            boolean announcement = false;
            if (document != null) {
                JsonObject config = document.getAsJsonObject("config");
                String main = config.get("title").getAsString(), subtitle = config.get("subtitle").getAsString();
                if (!main.isEmpty() || !subtitle.isEmpty()) {
                    title.textProperty().unbind();
                    title.setText((main.isEmpty() ? Controllers.launcherTitleProperty().get() : main) + (subtitle.isEmpty() ? "" : " · " + subtitle));
                }
                String color = config.get("title_color").getAsString();
                if (!color.isEmpty()) { title.textFillProperty().unbind(); title.setTextFill(Color.web(color)); }
                int size = config.get("title_size").getAsInt();
                if (size > 0) title.setStyle("-fx-font-size: " + size + "px;");
                String titleHtml = LauncherConfigClient.localizedHtml(config, "title_html", I18n.isUseChinese());
                if (!titleHtml.isBlank()) {
                    TextFlow rich = richText(titleHtml, title.getText(), title.textFillProperty());
                    if (!subtitle.isEmpty()) {
                        Text suffix = new Text(" · " + subtitle);
                        suffix.fillProperty().bind(title.textFillProperty());
                        rich.getChildren().add(suffix);
                    }
                    title.textProperty().unbind();
                    title.setText("");
                    title.setGraphic(rich);
                }
                announcement = config.get("announcement_enabled").getAsBoolean();
                if (announcement) {
                    Label heading = new Label(config.get("announcement_title").getAsString());
                    heading.getStyleClass().add("title");
                    Label body = new Label(config.get("announcement_body").getAsString());
                    body.setWrapText(true);
                    String headingHtml = LauncherConfigClient.localizedHtml(config, "announcement_title_html", I18n.isUseChinese());
                    String bodyHtml = LauncherConfigClient.localizedHtml(config, "announcement_html", I18n.isUseChinese());
                    Node headingNode = headingHtml.isBlank() ? heading : richText(headingHtml, heading.getText(), heading.textFillProperty());
                    Node bodyNode = bodyHtml.isBlank() ? body : richText(bodyHtml, body.getText(), body.textFillProperty());
                    VBox card = new VBox(12, headingNode, bodyNode);
                    card.getStyleClass().addAll("card", "announcement");
                    card.setStyle("-fx-padding: 16px;");
                    box.getChildren().add(card);
                }
                String address = config.get("server_address").getAsString();
                if (!address.isEmpty()) {
                    JFXButton server = new JFXButton("服务器：" + address + "（点击复制）");
                    server.getStyleClass().add("card");
                    server.setOnAction(e -> FXUtils.copyText(address));
                    box.getChildren().add(server);
                }
            }
            if (originalAnnouncement != null) { originalAnnouncement.setVisible(!announcement); originalAnnouncement.setManaged(!announcement); }
            box.setVisible(!box.getChildren().isEmpty());
            box.setManaged(!box.getChildren().isEmpty());
        };
        DOCUMENT.addListener((observable, oldValue, newValue) -> render.run());
        render.run();
        start();
    }

    /// Observes the current verified server wallpaper for the window background layer.
    public static ObservableValue<@Nullable Image> networkBackgroundProperty() {
        return NETWORK_BACKGROUND.getReadOnlyProperty();
    }

    /// Fetches the signed image by digest and falls back to the personal background on failure.
    private static @Nullable Image loadWallpaper(LauncherConfigClient client, JsonObject document, boolean allowDownload) {
        JsonObject config = document.getAsJsonObject("config");
        if (!config.has("network_background") || config.get("network_background").isJsonNull()) return null;
        try {
            byte[] bytes = client.wallpaper(config.getAsJsonObject("network_background"), allowDownload);
            Image image = FXUtils.loadImage(new java.io.ByteArrayInputStream(bytes),
                    "wallpaper." + config.getAsJsonObject("network_background").get("extension").getAsString());
            if (!image.isError()) return image;
            LOG.warning("[Launcher configuration] 网络背景解码失败");
        } catch (Exception e) {
            LOG.warning("[Launcher configuration] 网络背景无法加载：" + e.getMessage());
        }
        return null;
    }

    /// Reads optional appearance fields from both current and older publications.
    private static String appearance(JsonObject config, String field) {
        return config.has(field) && !config.get(field).isJsonNull() ? config.get(field).getAsString() : "";
    }

    /// Converts a small HTML subset to native text nodes, with no web engine or resource loading.
    private static TextFlow richText(String html, String fallback, ObservableValue<? extends Paint> color) {
        TextFlow result = new TextFlow();
        try {
            var parser = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            parser.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var document = parser.newDocumentBuilder().parse(new org.xml.sax.InputSource(new java.io.StringReader("<body>" + html + "</body>")));
            appendRich(result, document.getDocumentElement(), color, false, false, false, 0);
        } catch (Exception e) {
            result.getChildren().clear();
            Text text = new Text(fallback);
            text.fillProperty().bind(color);
            result.getChildren().add(text);
        }
        return result;
    }

    /// Walks the allowlisted formatting tags and emits only text.
    private static void appendRich(TextFlow flow, org.w3c.dom.Node parent, ObservableValue<? extends Paint> color,
                                   boolean bold, boolean italic, boolean underline, int depth) {
        if (depth > 32) throw new IllegalArgumentException("HTML 标签嵌套过深");
        for (int i = 0; i < parent.getChildNodes().getLength(); i++) {
            var node = parent.getChildNodes().item(i);
            if (node instanceof org.w3c.dom.Element element) {
                String tag = element.getTagName();
                if (element.hasAttributes() || !java.util.Set.of("b", "strong", "i", "em", "u", "br", "p", "div").contains(tag))
                    throw new IllegalArgumentException("不支持的 HTML 标签或属性");
                if (tag.equals("br")) {
                    flow.getChildren().add(new Text("\n"));
                } else {
                    if ((tag.equals("p") || tag.equals("div")) && !flow.getChildren().isEmpty())
                        flow.getChildren().add(new Text("\n"));
                    appendRich(flow, node, color, bold || tag.equals("b") || tag.equals("strong"),
                            italic || tag.equals("i") || tag.equals("em"), underline || tag.equals("u"), depth + 1);
                }
            } else if (node.getNodeType() == org.w3c.dom.Node.TEXT_NODE) {
                Text text = new Text(node.getTextContent());
                text.fillProperty().bind(color);
                text.setUnderline(underline);
                text.setStyle((bold ? "-fx-font-weight: bold;" : "") + (italic ? "-fx-font-style: italic;" : ""));
                flow.getChildren().add(text);
            }
        }
    }

    /// Applies allowlisted button styles and updates the label when either configuration or the selected game changes.
    static void bindLaunchButton(JFXButton button, Label label, Label detail, ObservableBooleanValue selected) {
        Runnable render = () -> {
            @Nullable JsonObject document = DOCUMENT.get();
            JsonObject config = document == null ? new JsonObject() : document.getAsJsonObject("config");
            String text = appearance(config, "launch_text");
            String color = appearance(config, "launch_color");
            String foreground = appearance(config, "launch_text_color");
            String radius = appearance(config, "launch_radius");
            label.setText(!selected.get() || text.isBlank()
                    ? org.jackhuang.hmcl.util.i18n.I18n.i18n(selected.get() ? "instance.launch" : "instance.launch.empty")
                    : text);
            button.setStyle((color.isEmpty() ? "" : "-fx-background-color:" + color + ";")
                    + (radius.isEmpty() ? "" : "-fx-background-radius:" + radius + " 0 0 " + radius + ";"));
            String textStyle = foreground.isEmpty() ? "" : "-fx-text-fill:" + foreground + ";";
            label.setStyle("-fx-font-size:16px;" + textStyle);
            detail.setStyle("-fx-font-size:12px;" + textStyle);
        };
        DOCUMENT.addListener(ignored -> render.run());
        selected.addListener(ignored -> render.run());
        button.getProperties().put("game-selected", selected);
        render.run();
    }
}
