/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ui;

import dev.akkariin.beacon.client.BeaconClient;
import dev.akkariin.beacon.compat.BeaconBaseScreen;
import dev.akkariin.beacon.compat.BeaconCompat;
import dev.akkariin.beacon.config.BeaconConfig;
import dev.akkariin.beacon.ipc.IpcServer;
import dev.akkariin.beacon.ipc.RelayClient;
import dev.akkariin.beacon.service.ui.BeaconKeyMappings;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Clean, restrained Ore-UI-inspired frosted-glass configuration screen for {@code config/beacon.json}.
 *
 * <p>Relies on Minecraft's native single-pass blur behind one obsidian-glass shell with crisp
 * hairline dividers, generous spacing, and smooth mouse-wheel scrolling.</p>
 */
public final class BeaconConfigScreen extends BeaconBaseScreen {

    private static final AtomicBoolean HOOKS_REGISTERED = new AtomicBoolean(false);
    private static volatile BeaconClient pendingOpenClient = null;
    private static int pendingOpenDelayTicks = 0;

    private static final int SECTION_HEADER_HEIGHT = 17;
    private static final int ROW_HEIGHT = 28;
    private static final int SECTION_GAP = 5;
    private static final int SCROLLBAR_WIDTH = 2;

    private enum StatusKind {
        IDLE,
        DIRTY,
        SAVED,
        ERROR
    }

    private enum EntryKind {
        SECTION,
        ROW
    }

    private record Entry(
            EntryKind kind,
            String key,
            Component label,
            Component hint,
            AbstractWidget control,
            AbstractWidget secondaryControl,
            boolean textWell,
            String fieldId
    ) {
        int height() {
            return kind == EntryKind.SECTION ? SECTION_HEADER_HEIGHT : ROW_HEIGHT;
        }
    }

    private final Screen parent;
    private final BeaconClient beaconClient;

    // Draft form state (retained across resize / KeyBindsScreen round-trips)
    private String draftDisplayName;
    private String draftHost;
    private String draftPort;
    private String draftToken;
    private boolean draftAuthEnabled;
    private String draftSessionTtl;
    private String draftRpcTimeout;
    private boolean draftAutoTest;
    private boolean draftAutoTestExit;
    private boolean draftNoHostMouseGrab;
    private boolean draftRunInBackground;
    private String draftBackgroundFps;
    private boolean draftRelayEnabled;
    private String draftRelayUrl;
    private String draftRelayToken;
    private String draftRelayName;
    private boolean tokenRevealed = false;
    private boolean relayTokenRevealed = false;
    private boolean draftInitialized = false;

    // Validation & status feedback
    private String invalidFieldId = null;
    private StatusKind statusKind = StatusKind.IDLE;
    private String statusText = "";
    private long statusSetAtMs = 0L;

    // Layout geometry
    private int panelX;
    private int panelY;
    private int panelW;
    private int panelH;
    private int bodyTop;
    private int bodyBottom;
    private int bodyLeft;
    private int bodyRight;
    private int contentHeight;

    // Smooth scrolling
    private double scrollOffset = 0.0;
    private double scrollTarget = 0.0;
    private long lastRenderNanos = System.nanoTime();
    private boolean draggingScrollbar = false;
    private double scrollbarGrabOffsetY = 0.0;

    // Entries & persistent controls
    private final List<Entry> entries = new ArrayList<>();
    private EditBox displayNameBox;
    private EditBox hostBox;
    private EditBox portBox;
    private EditBox tokenBox;
    private EditBox ttlBox;
    private EditBox timeoutBox;
    private EditBox bgFpsBox;
    private EditBox relayUrlBox;
    private EditBox relayTokenBox;
    private EditBox relayNameBox;
    private OreWidgets.OreToggle authToggle;
    private OreWidgets.OreToggle noHostGrabToggle;
    private OreWidgets.OreToggle runInBgToggle;
    private OreWidgets.OreToggle autoTestToggle;
    private OreWidgets.OreToggle autoTestExitToggle;
    private OreWidgets.OreToggle relayEnabledToggle;
    private OreWidgets.OreButton revealBtn;
    private OreWidgets.OreButton relayRevealBtn;
    private OreWidgets.OreButton relayPairBtn;
    private OreWidgets.OreButton relayRevokeBtn;
    private OreWidgets.OreKeyBadge abortKeyBadge;

    private OreWidgets.OreButton defaultsBtn;
    private OreWidgets.OreButton cancelBtn;
    private OreWidgets.OreButton saveBtn;

    public BeaconConfigScreen(Screen parent, BeaconClient beaconClient) {
        super(Component.translatable("beacon.config.title"));
        this.parent = parent;
        this.beaconClient = Objects.requireNonNull(beaconClient, "beaconClient");
        loadDraftFrom(beaconClient.getConfig());
    }

    /**
     * Registers the deferred {@code /beacon config} tick opener and a subtle entry button on {@link OptionsScreen}.
     */
    public static void registerHooks(BeaconClient beaconClient) {
        if (!HOOKS_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            BeaconClient target = pendingOpenClient;
            if (target == null) {
                return;
            }
            if (pendingOpenDelayTicks > 0) {
                pendingOpenDelayTicks--;
                return;
            }
            pendingOpenClient = null;
            BeaconCompat.get().setScreen(client, new BeaconConfigScreen(BeaconCompat.get().getScreen(client), target));
        });

        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (!(screen instanceof OptionsScreen)) {
                return;
            }
            int btnW = 58;
            int btnH = 20;
            int bx = scaledWidth - btnW - 8;
            // Place cleanly at the right edge of the Options footer; shift to top-right on very narrow windows.
            int by = scaledWidth >= 336 ? scaledHeight - 26 : 6;
            Button button = Button.builder(Component.translatable("beacon.config.entry"),
                            b -> BeaconCompat.get().setScreen(client, new BeaconConfigScreen(screen, beaconClient)))
                    .bounds(bx, by, btnW, btnH)
                    .build();
            Screens.getWidgets(screen).add(button);
        });
    }

    /**
     * Defers opening until the next client tick so chat commands like {@code /beacon config}
     * are not immediately overwritten by {@code ChatScreen} closing.
     */
    public static void openDeferred(BeaconClient beaconClient) {
        pendingOpenClient = beaconClient;
        pendingOpenDelayTicks = 1;
    }

    private void loadDraftFrom(BeaconConfig cfg) {
        this.draftDisplayName = cfg.getDisplayName();
        this.draftHost = cfg.getHost();
        this.draftPort = String.valueOf(cfg.getPort());
        this.draftToken = cfg.getConfiguredToken();
        this.draftAuthEnabled = cfg.isAuthEnabled();
        this.draftSessionTtl = String.valueOf(cfg.getDefaultSessionTtlMs());
        this.draftRpcTimeout = String.valueOf(cfg.getDefaultRpcTimeoutMs());
        this.draftAutoTest = cfg.isAutoTestEnabled();
        this.draftAutoTestExit = cfg.isAutoTestExitEnabled();
        this.draftNoHostMouseGrab = cfg.isNoHostMouseGrab();
        this.draftRunInBackground = cfg.isRunInBackground();
        this.draftBackgroundFps = String.valueOf(cfg.getBackgroundFps());
        this.draftRelayEnabled = cfg.isRelayEnabled();
        this.draftRelayUrl = cfg.getRelayUrl();
        this.draftRelayToken = cfg.getRelayToken();
        this.draftRelayName = cfg.getRelayName();
        this.draftInitialized = true;
        refreshDirtyAndValidation(false);
    }

    @Override
    protected void init() {
        super.init();
        if (!draftInitialized) {
            loadDraftFrom(beaconClient.getConfig());
        }

        this.entries.clear();

        // Centered responsive frosted-glass sheet
        this.panelW = Math.min(Math.max(260, this.width - 36), 464);
        this.panelH = Math.min(Math.max(168, this.height - 20), 336);
        this.panelX = (this.width - this.panelW) / 2;
        this.panelY = (this.height - this.panelH) / 2;

        this.bodyTop = this.panelY + BeaconUiTheme.HEADER_HEIGHT;
        this.bodyBottom = this.panelY + this.panelH - BeaconUiTheme.FOOTER_HEIGHT;
        this.bodyLeft = this.panelX + BeaconUiTheme.PAD_X;
        this.bodyRight = this.panelX + this.panelW - BeaconUiTheme.PAD_X;

        // Build input controls (registered via addWidget so ScreenService, focus & IME work natively while clipped)
        int wideInputW = Math.min(148, Math.max(96, this.panelW / 3));
        int numInputW = 76;
        int tokenInputW = Math.max(82, wideInputW - 40);

        this.displayNameBox = createEditBox("beacon.config.display_name", wideInputW, draftDisplayName, 64, "Beacon", val -> {
            this.draftDisplayName = val;
            refreshDirtyAndValidation(true);
        });
        this.hostBox = createEditBox("beacon.config.host", wideInputW, draftHost, 128, "127.0.0.1", val -> {
            this.draftHost = val;
            refreshDirtyAndValidation(true);
        });
        this.portBox = createEditBox("beacon.config.port", numInputW, draftPort, 5, "25580", val -> {
            this.draftPort = val;
            refreshDirtyAndValidation(true);
        });
        this.authToggle = new OreWidgets.OreToggle(
                0, 0, Component.translatable("beacon.config.auth"), draftAuthEnabled,
                val -> {
                    this.draftAuthEnabled = val;
                    refreshDirtyAndValidation(true);
                },
                this::isPointerInBody
        );
        this.tokenBox = createEditBox("beacon.config.token", tokenInputW, draftToken, 128, "", val -> {
            this.draftToken = val;
            refreshDirtyAndValidation(true);
        });
        this.tokenBox.setHint(Component.translatable("beacon.config.token.placeholder")
                .withStyle(Style.EMPTY.withColor(BeaconUiTheme.TEXT_MUTED)));
        this.tokenBox.addFormatter((str, firstIdx) -> tokenRevealed
                ? FormattedCharSequence.forward(str, Style.EMPTY)
                : FormattedCharSequence.forward("*".repeat(str.length()), Style.EMPTY));

        this.revealBtn = new OreWidgets.OreButton(
                0, 0, 36, 18,
                revealLabel(),
                OreWidgets.ButtonVariant.SECONDARY,
                () -> {
                    if (!isPointerInBody()) {
                        return;
                    }
                    this.tokenRevealed = !this.tokenRevealed;
                    this.revealBtn.setMessage(revealLabel());
                }
        );

        String abortLabel = BeaconKeyMappings.getAbortKeyLabel();
        int badgeW = Math.clamp(this.font.width(abortLabel) + 18, 42, 88);
        this.abortKeyBadge = new OreWidgets.OreKeyBadge(
                0, 0, badgeW, 18,
                Component.literal(abortLabel),
                () -> BeaconCompat.get().setScreen(this.minecraft, new KeyBindsScreen(this, this.minecraft.options)),
                this::isPointerInBody
        );

        this.ttlBox = createEditBox("beacon.config.session_ttl", numInputW, draftSessionTtl, 6, "15000", val -> {
            this.draftSessionTtl = val;
            refreshDirtyAndValidation(true);
        });
        this.timeoutBox = createEditBox("beacon.config.rpc_timeout", numInputW, draftRpcTimeout, 6, "10000", val -> {
            this.draftRpcTimeout = val;
            refreshDirtyAndValidation(true);
        });
        this.noHostGrabToggle = new OreWidgets.OreToggle(
                0, 0, Component.translatable("beacon.config.no_host_mouse_grab"), draftNoHostMouseGrab,
                val -> {
                    this.draftNoHostMouseGrab = val;
                    refreshDirtyAndValidation(true);
                },
                this::isPointerInBody
        );
        this.runInBgToggle = new OreWidgets.OreToggle(
                0, 0, Component.translatable("beacon.config.run_in_background"), draftRunInBackground,
                val -> {
                    this.draftRunInBackground = val;
                    refreshDirtyAndValidation(true);
                },
                this::isPointerInBody
        );
        this.bgFpsBox = createEditBox("beacon.config.background_fps", numInputW, draftBackgroundFps, 3, "0", val -> {
            this.draftBackgroundFps = val;
            refreshDirtyAndValidation(true);
        });
        this.autoTestToggle = new OreWidgets.OreToggle(
                0, 0, Component.translatable("beacon.config.auto_test"), draftAutoTest,
                val -> {
                    this.draftAutoTest = val;
                    refreshDirtyAndValidation(true);
                },
                this::isPointerInBody
        );
        this.autoTestExitToggle = new OreWidgets.OreToggle(
                0, 0, Component.translatable("beacon.config.auto_test_exit"), draftAutoTestExit,
                val -> {
                    this.draftAutoTestExit = val;
                    refreshDirtyAndValidation(true);
                },
                this::isPointerInBody
        );

        this.relayEnabledToggle = new OreWidgets.OreToggle(
                0, 0, Component.translatable("beacon.config.relay_enabled"), draftRelayEnabled,
                val -> {
                    this.draftRelayEnabled = val;
                    refreshDirtyAndValidation(true);
                },
                this::isPointerInBody
        );
        this.relayUrlBox = createEditBox("beacon.config.relay_url", wideInputW, draftRelayUrl, 256, "https://relay.example.com", val -> {
            this.draftRelayUrl = val;
            refreshDirtyAndValidation(true);
        });
        this.relayTokenBox = createEditBox("beacon.config.relay_token", tokenInputW, draftRelayToken, 256, "", val -> {
            this.draftRelayToken = val;
            refreshDirtyAndValidation(true);
        });
        this.relayTokenBox.addFormatter((str, firstIdx) -> relayTokenRevealed
                ? FormattedCharSequence.forward(str, Style.EMPTY)
                : FormattedCharSequence.forward("*".repeat(str.length()), Style.EMPTY));
        this.relayRevealBtn = new OreWidgets.OreButton(
                0, 0, 36, 18,
                revealLabel(relayTokenRevealed),
                OreWidgets.ButtonVariant.SECONDARY,
                () -> {
                    if (!isPointerInBody()) {
                        return;
                    }
                    this.relayTokenRevealed = !this.relayTokenRevealed;
                    this.relayRevealBtn.setMessage(revealLabel(relayTokenRevealed));
                }
        );
        this.relayNameBox = createEditBox("beacon.config.relay_name", wideInputW, draftRelayName, 64, "Beacon", val -> {
            this.draftRelayName = val;
            refreshDirtyAndValidation(true);
        });
        this.relayPairBtn = new OreWidgets.OreButton(
                0, 0, 48, 18,
                Component.translatable("beacon.config.relay_pair"),
                OreWidgets.ButtonVariant.SECONDARY,
                () -> {
                    if (!isPointerInBody()) return;
                    RelayClient relay = beaconClient.getRelayClient();
                    if (relay == null) return;
                    relay.requestNewPairCodeAsync(res -> this.minecraft.execute(() -> {
                        if (res.ok()) {
                            setStatus(StatusKind.SAVED, Component.translatable("beacon.config.relay_pair_code", res.pairCode()).getString());
                        } else {
                            setStatus(StatusKind.ERROR, res.error() != null ? res.error() : "Pair failed");
                        }
                    }));
                }
        );
        this.relayRevokeBtn = new OreWidgets.OreButton(
                0, 0, 52, 18,
                Component.translatable("beacon.config.relay_revoke"),
                OreWidgets.ButtonVariant.SECONDARY,
                () -> {
                    if (!isPointerInBody()) return;
                    RelayClient relay = beaconClient.getRelayClient();
                    if (relay == null) return;
                    relay.revokeTokensAsync(res -> this.minecraft.execute(() -> {
                        if (res.ok()) {
                            setStatus(StatusKind.SAVED, Component.translatable("beacon.config.relay_revoked", res.revoked()).getString());
                        } else {
                            setStatus(StatusKind.ERROR, res.error() != null ? res.error() : "Revoke failed");
                        }
                    }));
                }
        );

        // Build clean multi-section architectural sheet
        addSection("beacon.config.section.ipc");
        addRow("displayName", "beacon.config.display_name", "beacon.config.display_name.hint", displayNameBox, null, true);
        addRow("host", "beacon.config.host", "beacon.config.host.hint", hostBox, null, true);
        addRow("port", "beacon.config.port", "beacon.config.port.hint", portBox, null, true);
        addRow("auth", "beacon.config.auth", "beacon.config.auth.hint", authToggle, null, false);
        addRow("token", "beacon.config.token", "beacon.config.token.hint", tokenBox, revealBtn, true);

        addSection("beacon.config.section.relay");
        addRow("relayEnabled", "beacon.config.relay_enabled", "beacon.config.relay_enabled.hint", relayEnabledToggle, null, false);
        addRow("relayUrl", "beacon.config.relay_url", "beacon.config.relay_url.hint", relayUrlBox, null, true);
        addRow("relayToken", "beacon.config.relay_token", "beacon.config.relay_token.hint", relayTokenBox, relayRevealBtn, true);
        addRow("relayName", "beacon.config.relay_name", "beacon.config.relay_name.hint", relayNameBox, null, true);
        addRow("relayActions", "beacon.config.relay_actions", "beacon.config.relay_actions.hint", relayPairBtn, relayRevokeBtn, false);

        addSection("beacon.config.section.safety");
        addRow("abortKey", "beacon.config.abort_key", "beacon.config.abort_key.hint", abortKeyBadge, null, false);
        addRow("ttl", "beacon.config.session_ttl", "beacon.config.session_ttl.hint", ttlBox, null, true);
        addRow("timeout", "beacon.config.rpc_timeout", "beacon.config.rpc_timeout.hint", timeoutBox, null, true);

        addSection("beacon.config.section.automation");
        addRow("noHostMouseGrab", "beacon.config.no_host_mouse_grab", "beacon.config.no_host_mouse_grab.hint", noHostGrabToggle, null, false);
        addRow("runInBackground", "beacon.config.run_in_background", "beacon.config.run_in_background.hint", runInBgToggle, null, false);
        addRow("backgroundFps", "beacon.config.background_fps", "beacon.config.background_fps.hint", bgFpsBox, null, true);

        addSection("beacon.config.section.testing");
        addRow("autoTest", "beacon.config.auto_test", "beacon.config.auto_test.hint", autoTestToggle, null, false);
        addRow("autoTestExit", "beacon.config.auto_test_exit", "beacon.config.auto_test_exit.hint", autoTestExitToggle, null, false);

        // Register scrolled controls via addWidget (rendered inside scissor pass in renderContentLayer)
        for (Entry entry : entries) {
            if (entry.control != null) {
                addWidget(entry.control);
            }
            if (entry.secondaryControl != null) {
                addWidget(entry.secondaryControl);
            }
        }

        // Compute total scrollable content height
        int total = 4;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (i > 0 && e.kind == EntryKind.SECTION) {
                total += SECTION_GAP;
            }
            total += e.height();
        }
        this.contentHeight = total + 6;
        clampScroll();

        // Footer action buttons (always visible outside scissor)
        int footerY = this.bodyBottom + (BeaconUiTheme.FOOTER_HEIGHT - 20) / 2;
        int saveW = 54;
        int cancelW = 54;
        int defaultsW = 58;
        int rightX = this.bodyRight;

        this.saveBtn = new OreWidgets.OreButton(
                rightX - saveW, footerY, saveW, 20,
                Component.translatable("beacon.config.save"),
                OreWidgets.ButtonVariant.PRIMARY,
                this::handleSave
        );
        this.cancelBtn = new OreWidgets.OreButton(
                rightX - saveW - 6 - cancelW, footerY, cancelW, 20,
                Component.translatable("beacon.config.cancel"),
                OreWidgets.ButtonVariant.SECONDARY,
                this::onClose
        );
        this.defaultsBtn = new OreWidgets.OreButton(
                rightX - saveW - 6 - cancelW - 6 - defaultsW, footerY, defaultsW, 20,
                Component.translatable("beacon.config.defaults"),
                OreWidgets.ButtonVariant.GHOST,
                this::handleLoadDefaults
        );

        addWidget(defaultsBtn);
        addWidget(cancelBtn);
        addWidget(saveBtn);

        layoutScrolledControls();
        updateSaveButtonState();
    }

    private EditBox createEditBox(String labelKey, int width, String initial, int maxLen, String hintText, java.util.function.Consumer<String> onChange) {
        EditBox box = new EditBox(this.font, 0, 0, width - 10, 10, Component.translatable(labelKey));
        box.setBordered(false);
        box.setMaxLength(maxLen);
        box.setTextColor(BeaconUiTheme.TEXT_PRIMARY);
        box.setTextColorUneditable(BeaconUiTheme.TEXT_MUTED);
        box.setValue(initial != null ? initial : "");
        if (hintText != null && !hintText.isEmpty()) {
            box.setHint(Component.literal(hintText).withStyle(Style.EMPTY.withColor(BeaconUiTheme.TEXT_MUTED)));
        }
        box.setResponder(onChange);
        return box;
    }

    private void addSection(String translationKey) {
        entries.add(new Entry(EntryKind.SECTION, translationKey, Component.translatable(translationKey), null, null, null, false, null));
    }

    private void addRow(
            String fieldId,
            String labelKey,
            String hintKey,
            AbstractWidget control,
            AbstractWidget secondary,
            boolean textWell
    ) {
        entries.add(new Entry(
                EntryKind.ROW,
                fieldId,
                Component.translatable(labelKey),
                Component.translatable(hintKey),
                control,
                secondary,
                textWell,
                fieldId
        ));
    }

    private Component revealLabel() {
        return revealLabel(tokenRevealed);
    }

    private Component revealLabel(boolean revealed) {
        return Component.translatable(revealed ? "beacon.config.hide" : "beacon.config.show");
    }

    private boolean isPointerInBody() {
        Minecraft mc = this.minecraft;
        if (mc == null || mc.mouseHandler == null || mc.getWindow() == null) {
            return true;
        }
        double mx = mc.mouseHandler.getScaledXPos(mc.getWindow());
        double my = mc.mouseHandler.getScaledYPos(mc.getWindow());
        return mx >= panelX && mx <= panelX + panelW && my >= bodyTop && my < bodyBottom;
    }

    private int maxScroll() {
        int viewportH = Math.max(0, bodyBottom - bodyTop);
        return Math.max(0, contentHeight - viewportH);
    }

    private void clampScroll() {
        int max = maxScroll();
        scrollTarget = Math.clamp(scrollTarget, 0.0, max);
        scrollOffset = Math.clamp(scrollOffset, 0.0, max);
    }

    private void layoutScrolledControls() {
        int cursorY = bodyTop + 4 - (int) Math.round(scrollOffset);
        int rightEdge = maxScroll() > 0 ? bodyRight - 8 : bodyRight;

        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (i > 0 && e.kind == EntryKind.SECTION) {
                cursorY += SECTION_GAP;
            }
            int rowH = e.height();
            boolean inView = cursorY + rowH > bodyTop && cursorY < bodyBottom;

            if (e.kind == EntryKind.ROW && e.control != null) {
                int centerY = cursorY + rowH / 2;
                if (e.secondaryControl != null) {
                    int secW = e.secondaryControl.getWidth();
                    int secH = e.secondaryControl.getHeight();
                    int secX = rightEdge - secW;
                    int secY = centerY - secH / 2;
                    e.secondaryControl.setPosition(secX, secY);
                    BeaconCompat.get().setWidgetVisible(e.secondaryControl, inView);
                    e.secondaryControl.active = inView;

                    if (e.textWell) {
                        int wellW = e.control.getWidth() + 10;
                        int wellX = secX - 4 - wellW;
                        e.control.setPosition(wellX + 5, centerY - 4);
                    } else {
                        int cx = secX - 4 - e.control.getWidth();
                        e.control.setPosition(cx, centerY - e.control.getHeight() / 2);
                    }
                } else if (e.textWell) {
                    int wellW = e.control.getWidth() + 10;
                    int wellX = rightEdge - wellW;
                    e.control.setPosition(wellX + 5, centerY - 4);
                } else {
                    int cx = rightEdge - e.control.getWidth();
                    e.control.setPosition(cx, centerY - e.control.getHeight() / 2);
                }
                BeaconCompat.get().setWidgetVisible(e.control, inView);
                e.control.active = inView;
            }
            cursorY += rowH;
        }
    }

    private boolean isDirty() {
        BeaconConfig current = beaconClient.getConfig();
        if (current == null) {
            return false;
        }
        return !Objects.equals(BeaconConfig.sanitizeDisplayName(draftDisplayName), current.getDisplayName())
                || !Objects.equals(safeTrim(draftHost), current.getHost())
                || !Objects.equals(safeTrim(draftPort), String.valueOf(current.getPort()))
                || !Objects.equals(safeTrim(draftToken), current.getConfiguredToken())
                || draftAuthEnabled != current.isAuthEnabled()
                || !Objects.equals(safeTrim(draftSessionTtl), String.valueOf(current.getDefaultSessionTtlMs()))
                || !Objects.equals(safeTrim(draftRpcTimeout), String.valueOf(current.getDefaultRpcTimeoutMs()))
                || draftAutoTest != current.isAutoTestEnabled()
                || draftAutoTestExit != current.isAutoTestExitEnabled()
                || draftNoHostMouseGrab != current.isNoHostMouseGrab()
                || draftRunInBackground != current.isRunInBackground()
                || !Objects.equals(safeTrim(draftBackgroundFps), String.valueOf(current.getBackgroundFps()))
                || draftRelayEnabled != current.isRelayEnabled()
                || !Objects.equals(BeaconConfig.normalizeRelayUrl(draftRelayUrl), current.getRelayUrl())
                || !Objects.equals(safeTrim(draftRelayToken), current.getRelayToken())
                || !Objects.equals(safeTrim(draftRelayName), current.getRelayName());
    }

    private BeaconConfig parseDraftOrSetError() {
        String host = safeTrim(draftHost);
        if (host.isEmpty()) {
            this.invalidFieldId = "host";
            setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.host").getString());
            return null;
        }
        int port;
        try {
            port = Integer.parseInt(safeTrim(draftPort));
        } catch (NumberFormatException e) {
            this.invalidFieldId = "port";
            setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.port").getString());
            return null;
        }
        if (port < 0 || port > 65535) {
            this.invalidFieldId = "port";
            setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.port").getString());
            return null;
        }
        long ttl;
        try {
            ttl = Long.parseLong(safeTrim(draftSessionTtl));
        } catch (NumberFormatException e) {
            this.invalidFieldId = "ttl";
            setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.ttl",
                    BeaconConfig.MIN_SESSION_TTL_MS, BeaconConfig.MAX_SESSION_TTL_MS).getString());
            return null;
        }
        if (ttl < BeaconConfig.MIN_SESSION_TTL_MS || ttl > BeaconConfig.MAX_SESSION_TTL_MS) {
            this.invalidFieldId = "ttl";
            setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.ttl",
                    BeaconConfig.MIN_SESSION_TTL_MS, BeaconConfig.MAX_SESSION_TTL_MS).getString());
            return null;
        }
        long timeout;
        try {
            timeout = Long.parseLong(safeTrim(draftRpcTimeout));
        } catch (NumberFormatException e) {
            this.invalidFieldId = "timeout";
            setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.timeout",
                    BeaconConfig.MIN_RPC_TIMEOUT_MS, BeaconConfig.MAX_RPC_TIMEOUT_MS).getString());
            return null;
        }
        if (timeout < BeaconConfig.MIN_RPC_TIMEOUT_MS || timeout > BeaconConfig.MAX_RPC_TIMEOUT_MS) {
            this.invalidFieldId = "timeout";
            setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.timeout",
                    BeaconConfig.MIN_RPC_TIMEOUT_MS, BeaconConfig.MAX_RPC_TIMEOUT_MS).getString());
            return null;
        }

        int bgFps;
        try {
            bgFps = Integer.parseInt(safeTrim(draftBackgroundFps));
        } catch (NumberFormatException e) {
            this.invalidFieldId = "backgroundFps";
            setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.background_fps").getString());
            return null;
        }
        if (bgFps != 0 && (bgFps < BeaconConfig.MIN_BACKGROUND_FPS || bgFps > BeaconConfig.MAX_BACKGROUND_FPS)) {
            this.invalidFieldId = "backgroundFps";
            setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.background_fps").getString());
            return null;
        }

        String relayUrl = BeaconConfig.normalizeRelayUrl(draftRelayUrl);
        String relayToken = safeTrim(draftRelayToken);
        if (draftRelayEnabled) {
            if (!RelayClient.isValidRelayUrl(relayUrl)) {
                this.invalidFieldId = "relayUrl";
                setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.relay_url").getString());
                return null;
            }
            if (relayToken.isEmpty()) {
                this.invalidFieldId = "relayToken";
                setStatus(StatusKind.ERROR, Component.translatable("beacon.config.error.relay_token").getString());
                return null;
            }
        }

        this.invalidFieldId = null;
        return new BeaconConfig(
                host,
                port,
                safeTrim(draftToken),
                draftAuthEnabled,
                BeaconKeyMappings.getAbortKeyLabel(),
                ttl,
                timeout,
                draftAutoTest,
                draftAutoTestExit,
                draftNoHostMouseGrab,
                draftRunInBackground,
                bgFps,
                draftRelayEnabled,
                relayUrl,
                relayToken,
                safeTrim(draftRelayName),
                BeaconConfig.sanitizeDisplayName(draftDisplayName)
        );
    }

    private void refreshDirtyAndValidation(boolean clearSavedMessage) {
        if (clearSavedMessage && statusKind == StatusKind.SAVED) {
            statusKind = StatusKind.IDLE;
            statusText = "";
        }
        BeaconConfig valid = parseDraftOrSetError();
        if (valid != null) {
            if (isDirty()) {
                setStatus(StatusKind.DIRTY, Component.translatable("beacon.config.status.unsaved").getString());
            } else if (statusKind != StatusKind.SAVED) {
                setStatus(StatusKind.IDLE, "config/" + BeaconConfig.FILE_NAME);
            }
        }
        updateSaveButtonState();
    }

    private void updateSaveButtonState() {
        if (saveBtn != null) {
            boolean ipcStopped = beaconClient.getIpcServer() == null || !beaconClient.getIpcServer().isRunning();
            saveBtn.active = invalidFieldId == null && (isDirty() || ipcStopped);
        }
    }

    private void setStatus(StatusKind kind, String text) {
        this.statusKind = kind;
        this.statusText = text != null ? text : "";
        this.statusSetAtMs = System.currentTimeMillis();
    }

    private void handleLoadDefaults() {
        BeaconConfig defaults = BeaconConfig.createDefault();
        this.draftDisplayName = defaults.getDisplayName();
        this.draftHost = defaults.getHost();
        this.draftPort = String.valueOf(defaults.getPort());
        this.draftToken = "";
        this.draftAuthEnabled = defaults.isAuthEnabled();
        this.draftSessionTtl = String.valueOf(defaults.getDefaultSessionTtlMs());
        this.draftRpcTimeout = String.valueOf(defaults.getDefaultRpcTimeoutMs());
        this.draftAutoTest = defaults.isAutoTestEnabled();
        this.draftAutoTestExit = defaults.isAutoTestExitEnabled();
        this.draftNoHostMouseGrab = defaults.isNoHostMouseGrab();
        this.draftRunInBackground = defaults.isRunInBackground();
        this.draftBackgroundFps = String.valueOf(defaults.getBackgroundFps());
        this.draftRelayEnabled = defaults.isRelayEnabled();
        this.draftRelayUrl = defaults.getRelayUrl();
        this.draftRelayToken = defaults.getRelayToken();
        this.draftRelayName = defaults.getRelayName();

        if (displayNameBox != null) displayNameBox.setValue(draftDisplayName);
        if (hostBox != null) hostBox.setValue(draftHost);
        if (portBox != null) portBox.setValue(draftPort);
        if (tokenBox != null) tokenBox.setValue(draftToken);
        if (ttlBox != null) ttlBox.setValue(draftSessionTtl);
        if (timeoutBox != null) timeoutBox.setValue(draftRpcTimeout);
        if (bgFpsBox != null) bgFpsBox.setValue(draftBackgroundFps);
        if (relayUrlBox != null) relayUrlBox.setValue(draftRelayUrl);
        if (relayTokenBox != null) relayTokenBox.setValue(draftRelayToken);
        if (relayNameBox != null) relayNameBox.setValue(draftRelayName);
        if (authToggle != null) authToggle.setValue(draftAuthEnabled, true);
        if (noHostGrabToggle != null) noHostGrabToggle.setValue(draftNoHostMouseGrab, true);
        if (runInBgToggle != null) runInBgToggle.setValue(draftRunInBackground, true);
        if (autoTestToggle != null) autoTestToggle.setValue(draftAutoTest, true);
        if (autoTestExitToggle != null) autoTestExitToggle.setValue(draftAutoTestExit, true);
        if (relayEnabledToggle != null) relayEnabledToggle.setValue(draftRelayEnabled, true);
        refreshDirtyAndValidation(true);
    }

    private void handleSave() {
        BeaconConfig parsed = parseDraftOrSetError();
        if (parsed == null) {
            updateSaveButtonState();
            return;
        }
        BeaconClient.ConfigApplyOutcome outcome = beaconClient.applyAndSaveConfig(parsed);
        if (!outcome.saved()) {
            setStatus(StatusKind.ERROR, outcome.error() != null ? outcome.error() : "Failed to save config");
            updateSaveButtonState();
            return;
        }
        loadDraftFrom(beaconClient.getConfig());
        if (outcome.ipcRestarted()) {
            IpcServer ipc = beaconClient.getIpcServer();
            String endpoint = (ipc != null && ipc.isRunning())
                    ? ipc.getHost() + ":" + ipc.getPort()
                    : parsed.getHost() + ":" + parsed.getPort();
            setStatus(StatusKind.SAVED, Component.translatable("beacon.config.status.restarted", endpoint).getString());
        } else {
            setStatus(StatusKind.SAVED, Component.translatable("beacon.config.status.saved").getString());
        }
        updateSaveButtonState();
    }

    private void ensureFocusedControlVisible() {
        var focused = this.getFocused();
        if (focused == null) {
            return;
        }
        int cursorY = 4;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (i > 0 && e.kind == EntryKind.SECTION) {
                cursorY += SECTION_GAP;
            }
            if (e.control == focused || e.secondaryControl == focused) {
                int viewportH = bodyBottom - bodyTop;
                if (cursorY < scrollTarget + 4) {
                    scrollTarget = Math.max(0, cursorY - 4);
                } else if (cursorY + e.height() > scrollTarget + viewportH - 4) {
                    scrollTarget = Math.min(maxScroll(), cursorY + e.height() - viewportH + 4);
                }
                return;
            }
            cursorY += e.height();
        }
    }

    @Override
    protected void renderBackgroundLayer(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        renderBlurredSceneBackdrop(graphics, partialTick);
        BeaconUiTheme.drawBackdropScrim(graphics, this.width, this.height);
        BeaconUiTheme.drawGlassShell(graphics, panelX, panelY, panelW, panelH);
    }

    @Override
    protected void renderContentLayer(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        long now = System.nanoTime();
        float dt = Math.clamp((now - lastRenderNanos) / 1_000_000_000.0f, 0.0f, 0.05f);
        lastRenderNanos = now;

        // Exponential smooth scroll settling
        clampScroll();
        scrollOffset += (scrollTarget - scrollOffset) * (1.0 - Math.exp(-16.0 * dt));
        if (Math.abs(scrollTarget - scrollOffset) < 0.1) {
            scrollOffset = scrollTarget;
        }

        // Fade saved status quietly back to idle after 3.5 seconds
        if (statusKind == StatusKind.SAVED && System.currentTimeMillis() - statusSetAtMs > 3500L && !isDirty()) {
            setStatus(StatusKind.IDLE, "config/" + BeaconConfig.FILE_NAME);
        }

        layoutScrolledControls();
        renderHeader(graphics);
        renderScrollableBody(graphics, mouseX, mouseY, partialTick);
        renderFooter(graphics, mouseX, mouseY, partialTick);
    }

    private void renderHeader(GuiGraphicsExtractor graphics) {
        int logoX = this.bodyLeft;
        int logoY = this.panelY + (BeaconUiTheme.HEADER_HEIGHT - 14) / 2;
        BeaconUiTheme.drawBeaconLogo(graphics, logoX, logoY);

        int titleX = logoX + 22;
        int titleY = this.panelY + (BeaconUiTheme.HEADER_HEIGHT - 8) / 2;
        String modTitle = "Beacon";
        graphics.text(this.font, modTitle, titleX, titleY, BeaconUiTheme.TEXT_PRIMARY, true);
        int subX = titleX + this.font.width(modTitle) + 6;
        graphics.text(this.font, Component.translatable("beacon.config.subtitle"), subX, titleY, BeaconUiTheme.TEXT_MUTED, false);

        // Live IPC status pill on the right
        IpcServer ipc = beaconClient.getIpcServer();
        BeaconConfig cfg = beaconClient.getConfig();
        boolean running = ipc != null && ipc.isRunning();
        int dotColor;
        String pillText;
        if (!running) {
            dotColor = BeaconUiTheme.STATUS_ERROR;
            pillText = Component.translatable("beacon.config.pill.stopped").getString();
        } else if (!cfg.isAuthEnabled()) {
            dotColor = BeaconUiTheme.STATUS_WARN;
            pillText = ipc.getHost() + ":" + ipc.getPort();
        } else {
            dotColor = BeaconUiTheme.STATUS_OK;
            pillText = ipc.getHost() + ":" + ipc.getPort();
        }

        int maxPillW = Math.max(70, this.panelW - (subX - this.panelX) - 70);
        String clippedPill = BeaconUiTheme.clip(this.font, pillText, maxPillW - 18);
        int pillW = this.font.width(clippedPill) + 19;
        int pillH = 16;
        int pillX = this.bodyRight - pillW;
        int pillY = this.panelY + (BeaconUiTheme.HEADER_HEIGHT - pillH) / 2;

        graphics.fill(pillX, pillY, pillX + pillW, pillY + pillH, BeaconUiTheme.PILL_BG);
        graphics.outline(pillX, pillY, pillW, pillH, BeaconUiTheme.HAIRLINE);
        // Clean 4x4 square pixel status dot (MC native geometry)
        graphics.fill(pillX + 6, pillY + 6, pillX + 10, pillY + 10, dotColor);
        graphics.text(this.font, clippedPill, pillX + 14, pillY + 4, BeaconUiTheme.TEXT_SECONDARY, false);

        BeaconUiTheme.drawHairline(graphics, panelX + 1, bodyTop - 1, panelW - 2, BeaconUiTheme.HAIRLINE);
    }

    private void renderScrollableBody(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        int maxS = maxScroll();
        int contentRight = maxS > 0 ? bodyRight - 8 : bodyRight;
        boolean pointerInBody = mouseX >= panelX + 1 && mouseX < panelX + panelW - 1
                && mouseY >= bodyTop && mouseY < bodyBottom;

        graphics.enableScissor(panelX + 1, bodyTop, panelX + panelW - 1, bodyBottom);

        int cursorY = bodyTop + 4 - (int) Math.round(scrollOffset);
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (i > 0 && e.kind == EntryKind.SECTION) {
                cursorY += SECTION_GAP;
            }
            int rowH = e.height();
            boolean inView = cursorY + rowH > bodyTop && cursorY < bodyBottom;

            if (inView) {
                if (e.kind == EntryKind.SECTION) {
                    graphics.text(this.font, e.label.getString().toUpperCase(),
                            bodyLeft, cursorY + 5, BeaconUiTheme.ACCENT_TEXT, false);
                    int lineX = bodyLeft + this.font.width(e.label.getString().toUpperCase()) + 8;
                    if (lineX < contentRight - 4) {
                        BeaconUiTheme.drawHairline(graphics, lineX, cursorY + 9, contentRight - lineX, BeaconUiTheme.HAIRLINE);
                    }
                } else {
                    boolean rowHovered = pointerInBody && mouseY >= cursorY && mouseY < cursorY + rowH;
                    if (rowHovered) {
                        graphics.fill(panelX + 8, cursorY + 1, panelX + panelW - (maxS > 0 ? 11 : 8), cursorY + rowH - 1,
                                BeaconUiTheme.ROW_HOVER);
                    }

                    // Determine right control span so labels never overlap inputs
                    int controlLeftX = contentRight;
                    if (e.secondaryControl != null) {
                        controlLeftX = Math.min(controlLeftX, e.secondaryControl.getX());
                    }
                    if (e.control != null) {
                        controlLeftX = Math.min(controlLeftX, e.textWell ? e.control.getX() - 5 : e.control.getX());
                    }
                    int labelMaxW = Math.max(60, controlLeftX - bodyLeft - 12);

                    graphics.text(this.font, BeaconUiTheme.clip(this.font, e.label.getString(), labelMaxW),
                            bodyLeft, cursorY + 5, BeaconUiTheme.TEXT_PRIMARY, true);
                    String hintStr = e.hint != null ? e.hint.getString() : null;
                    if ("relayActions".equals(e.fieldId)) {
                        RelayClient relay = beaconClient.getRelayClient();
                        if (relay != null) {
                            RelayClient.Status st = relay.getStatus();
                            if (st.hasActivePairCode()) {
                                long left = Math.max(0L, (st.pairExpiresAtMs() - System.currentTimeMillis()) / 1000L);
                                hintStr = Component.translatable("beacon.config.relay_pair_status", st.pairCode(), left).getString();
                            } else if (st.state() == RelayClient.State.ERROR && !st.lastError().isBlank()) {
                                hintStr = st.lastError();
                            } else {
                                hintStr = st.state().name();
                            }
                        }
                    }
                    if (hintStr != null) {
                        graphics.text(this.font, BeaconUiTheme.clip(this.font, hintStr, labelMaxW),
                                bodyLeft, cursorY + 16, BeaconUiTheme.TEXT_SECONDARY, false);
                    }

                    // Draw recessed glass well behind borderless native EditBox
                    if (e.textWell && e.control instanceof EditBox box) {
                        int wellX = box.getX() - 5;
                        int wellY = cursorY + rowH / 2 - 9;
                        int wellW = box.getWidth() + 10;
                        int wellH = 18;
                        boolean wellHover = pointerInBody && mouseX >= wellX && mouseX < wellX + wellW
                                && mouseY >= wellY && mouseY < wellY + wellH;
                        boolean invalid = e.fieldId != null && e.fieldId.equals(invalidFieldId);
                        BeaconUiTheme.drawInputWell(graphics, wellX, wellY, wellW, wellH, box.isFocused(), wellHover, invalid);
                    }

                    if (e.control != null) {
                        BeaconCompat.get().extractWidget(e.control, graphics, mouseX, mouseY, partialTick);
                    }
                    if (e.secondaryControl != null) {
                        BeaconCompat.get().extractWidget(e.secondaryControl, graphics, mouseX, mouseY, partialTick);
                    }

                    // Subtle bottom row hairline (skip before a new section)
                    boolean nextIsRow = (i + 1 < entries.size()) && entries.get(i + 1).kind == EntryKind.ROW;
                    if (nextIsRow) {
                        BeaconUiTheme.drawHairline(graphics, bodyLeft, cursorY + rowH - 1, contentRight - bodyLeft, 0x10FFFFFF);
                    }
                }
            }
            cursorY += rowH;
        }

        graphics.disableScissor();

        // Ultra-thin 2px scrollbar only when content overflows
        if (maxS > 0) {
            int trackX = panelX + panelW - 6;
            int trackY = bodyTop + 6;
            int trackH = Math.max(20, (bodyBottom - bodyTop) - 12);
            graphics.fill(trackX, trackY, trackX + SCROLLBAR_WIDTH, trackY + trackH, BeaconUiTheme.SCROLL_TRACK);

            int thumbH = Math.max(18, Math.round(trackH * ((float) (bodyBottom - bodyTop) / contentHeight)));
            int travel = Math.max(1, trackH - thumbH);
            int thumbY = trackY + Math.round((float) (scrollOffset / maxS) * travel);
            boolean hoverBar = draggingScrollbar || (mouseX >= trackX - 4 && mouseX <= trackX + SCROLLBAR_WIDTH + 4
                    && mouseY >= trackY && mouseY <= trackY + trackH);
            graphics.fill(trackX, thumbY, trackX + SCROLLBAR_WIDTH, thumbY + thumbH,
                    hoverBar ? BeaconUiTheme.SCROLL_THUMB_HOVER : BeaconUiTheme.SCROLL_THUMB);
        }
    }

    private void renderFooter(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        BeaconUiTheme.drawHairline(graphics, panelX + 1, bodyBottom, panelW - 2, BeaconUiTheme.HAIRLINE);

        int textY = bodyBottom + (BeaconUiTheme.FOOTER_HEIGHT - 8) / 2;
        int maxStatusW = Math.max(40, defaultsBtn.getX() - bodyLeft - 14);
        int textX = bodyLeft;

        switch (statusKind) {
            case ERROR -> {
                graphics.fill(textX, textY + 2, textX + 4, textY + 6, BeaconUiTheme.STATUS_ERROR);
                graphics.text(this.font, BeaconUiTheme.clip(this.font, statusText, maxStatusW - 8),
                        textX + 8, textY, BeaconUiTheme.STATUS_ERROR, false);
            }
            case SAVED -> {
                graphics.fill(textX, textY + 2, textX + 4, textY + 6, BeaconUiTheme.ACCENT_TEXT);
                graphics.text(this.font, BeaconUiTheme.clip(this.font, statusText, maxStatusW - 8),
                        textX + 8, textY, BeaconUiTheme.ACCENT_TEXT, false);
            }
            case DIRTY -> {
                graphics.fill(textX, textY + 2, textX + 4, textY + 6, BeaconUiTheme.STATUS_WARN);
                graphics.text(this.font, BeaconUiTheme.clip(this.font, statusText, maxStatusW - 8),
                        textX + 8, textY, BeaconUiTheme.TEXT_SECONDARY, false);
            }
            case IDLE -> graphics.text(this.font, BeaconUiTheme.clip(this.font, statusText, maxStatusW),
                    textX, textY, BeaconUiTheme.TEXT_MUTED, false);
        }

        BeaconCompat.get().extractWidget(defaultsBtn, graphics, mouseX, mouseY, partialTick);
        BeaconCompat.get().extractWidget(cancelBtn, graphics, mouseX, mouseY, partialTick);
        BeaconCompat.get().extractWidget(saveBtn, graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (maxScroll() > 0 && mouseX >= panelX && mouseX <= panelX + panelW
                && mouseY >= bodyTop && mouseY < bodyBottom) {
            scrollTarget = Math.clamp(scrollTarget - scrollY * 22.0, 0.0, maxScroll());
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mx = event.x();
        double my = event.y();

        // Scrollbar drag start
        int maxS = maxScroll();
        if (maxS > 0) {
            int trackX = panelX + panelW - 6;
            int trackY = bodyTop + 6;
            int trackH = Math.max(20, (bodyBottom - bodyTop) - 12);
            if (mx >= trackX - 5 && mx <= trackX + SCROLLBAR_WIDTH + 5 && my >= trackY && my <= trackY + trackH) {
                int thumbH = Math.max(18, Math.round(trackH * ((float) (bodyBottom - bodyTop) / contentHeight)));
                int travel = Math.max(1, trackH - thumbH);
                int thumbY = trackY + Math.round((float) (scrollOffset / maxS) * travel);
                draggingScrollbar = true;
                scrollbarGrabOffsetY = (my >= thumbY && my <= thumbY + thumbH) ? (my - thumbY) : (thumbH / 2.0);
                updateScrollFromMouse(my, trackY, travel, maxS);
                return true;
            }
        }

        // Prevent clicking scrolled-out body widgets underneath the header/footer
        if (my < bodyTop || my >= bodyBottom) {
            for (OreWidgets.OreButton btn : List.of(defaultsBtn, cancelBtn, saveBtn)) {
                if (btn.mouseClicked(event, doubleClick)) {
                    this.setFocused(btn);
                    this.setDragging(true);
                    return true;
                }
            }
            return false;
        }

        // Allow clicking anywhere inside a recessed EditBox well to focus it
        for (Entry e : entries) {
            if (e.textWell && e.control instanceof EditBox box && BeaconCompat.get().isWidgetVisible(box)) {
                int wellX = box.getX() - 5;
                int wellY = box.getY() - 5;
                int wellW = box.getWidth() + 10;
                int wellH = 18;
                if (mx >= wellX && mx < wellX + wellW && my >= wellY && my < wellY + wellH) {
                    this.setFocused(box);
                    box.mouseClicked(event, doubleClick);
                    this.setDragging(true);
                    return true;
                }
            }
        }

        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (draggingScrollbar) {
            int maxS = maxScroll();
            int trackY = bodyTop + 6;
            int trackH = Math.max(20, (bodyBottom - bodyTop) - 12);
            int thumbH = Math.max(18, Math.round(trackH * ((float) (bodyBottom - bodyTop) / contentHeight)));
            int travel = Math.max(1, trackH - thumbH);
            updateScrollFromMouse(event.y(), trackY, travel, maxS);
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (draggingScrollbar) {
            draggingScrollbar = false;
            return true;
        }
        boolean handled = false;
        if (defaultsBtn != null) handled |= defaultsBtn.mouseReleased(event);
        if (cancelBtn != null) handled |= cancelBtn.mouseReleased(event);
        if (saveBtn != null) handled |= saveBtn.mouseReleased(event);
        return super.mouseReleased(event) || handled;
    }

    private void updateScrollFromMouse(double my, int trackY, int travel, int maxS) {
        double ratio = Math.clamp((my - scrollbarGrabOffsetY - trackY) / travel, 0.0, 1.0);
        scrollTarget = ratio * maxS;
        scrollOffset = scrollTarget;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        boolean handled = super.keyPressed(event);
        ensureFocusedControlVisible();
        return handled;
    }

    @Override
    public void onClose() {
        BeaconCompat.get().setScreen(this.minecraft, this.parent);
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }
}
