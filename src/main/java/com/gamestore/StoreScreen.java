package com.gamestore;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class StoreScreen extends Screen {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gamestore-network");
        t.setDaemon(true);
        return t;
    });

    private final Screen parent;
    private final Modrinth modrinth;
    private Modrinth.Type type = Modrinth.Type.MOD;
    private List<Modrinth.Project> results = List.of();
    private EditBox searchBox;
    private String query = "";
    private String status = "";
    private int page = 0;
    private int searchNumber = 0;
    private boolean loaded = false;

    public StoreScreen(Screen parent) {
        super(Component.literal("Game Store"));
        this.parent = parent;
        String version = FabricLoader.getInstance().getModContainer("minecraft").orElseThrow()
                .getMetadata().getVersion().getFriendlyString();
        this.modrinth = new Modrinth(version, FabricLoader.getInstance().getGameDir());
    }

    private int rows() {
        return Math.max(1, (height - 112) / 24);
    }

    @Override
    protected void init() {
        int left = width / 2 - 155;
        tab("Mods", Modrinth.Type.MOD, left);
        tab("Resource Packs", Modrinth.Type.RESOURCE_PACK, left + 104);
        tab("Shaders", Modrinth.Type.SHADER, left + 208);

        searchBox = new EditBox(font, left, 46, 240, 20, Component.literal("Search"));
        searchBox.setMaxLength(100);
        searchBox.setValue(query);
        searchBox.setResponder(text -> query = text);
        addRenderableWidget(searchBox);
        button("Search", left + 245, 46, 65, () -> { page = 0; search(); });

        for (int i = 0; i < Math.min(results.size(), rows()); i++) {
            Modrinth.Project project = results.get(i);
            button("Download", left + 240, 72 + i * 24, 70, () -> install(project));
        }

        int bottom = height - 26;
        button("< Prev", left, bottom, 70, () -> { if (page > 0) { page--; search(); } });
        button("Back", width / 2 - 40, bottom, 80, this::onClose);
        button("Next >", left + 240, bottom, 70, () -> { if (!results.isEmpty()) { page++; search(); } });

        if (!loaded) {
            loaded = true;
            search();
        }
    }

    private void tab(String label, Modrinth.Type value, int x) {
        Button b = button(label, x, 22, 102, () -> {
            type = value;
            page = 0;
            results = List.of();
            search();
            rebuildWidgets();
        });
        b.active = type != value;
    }

    private Button button(String label, int x, int y, int w, Runnable action) {
        return addRenderableWidget(Button.builder(Component.literal(label), b -> action.run())
                .bounds(x, y, w, 20).build());
    }

    private void search() {
        int number = ++searchNumber;
        Modrinth.Type wanted = type;
        String text = query;
        int limit = rows();
        int offset = page * limit;
        status = "Loading...";
        WORKER.execute(() -> {
            try {
                List<Modrinth.Project> found = modrinth.search(wanted, text, offset, limit);
                minecraft.execute(() -> {
                    if (number != searchNumber) return;
                    results = found;
                    status = found.isEmpty() ? "Nothing found" : "Page " + (offset / limit + 1);
                    if (minecraft.gui.screen() == this) rebuildWidgets();
                });
            } catch (Exception e) {
                minecraft.execute(() -> status = "Error: " + e.getMessage());
            }
        });
    }

    private void install(Modrinth.Project project) {
        Modrinth.Type wanted = type;
        status = "Downloading " + project.title() + "...";
        WORKER.execute(() -> {
            String message;
            try {
                int files = modrinth.install(wanted, project.id());
                if (files == 0) message = "Already installed";
                else if (wanted == Modrinth.Type.MOD) message = "Done! Restart the game to load it";
                else if (wanted == Modrinth.Type.SHADER) message = "Done! Select it in the Iris shader menu";
                else message = "Done! Enable it in Options > Resource Packs";
            } catch (Exception e) {
                message = "Error: " + e.getMessage();
            }
            String finalMessage = message;
            minecraft.execute(() -> status = finalMessage);
        });
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        centered(graphics, title.getString(), 8, 0xFFFFFFFF);
        int left = width / 2 - 155;
        for (int i = 0; i < Math.min(results.size(), rows()); i++) {
            Modrinth.Project p = results.get(i);
            graphics.text(font, font.plainSubstrByWidth(p.title(), 230), left, 73 + i * 24, 0xFFFFFFFF, true);
            graphics.text(font, p.downloads() + " downloads", left, 83 + i * 24, 0xFFAAAAAA, true);
        }
        centered(graphics, status, height - 38, 0xFFFFFF55);
    }

    private void centered(GuiGraphicsExtractor graphics, String text, int y, int color) {
        graphics.text(font, text, (width - font.width(text)) / 2, y, color, true);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
