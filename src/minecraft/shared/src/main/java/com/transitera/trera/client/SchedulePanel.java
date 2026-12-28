package com.transitera.trera.client;

import com.transitera.trera.core.DispatchRules;
import com.transitera.trera.core.DispatchRules.Mode;
import com.transitera.trera.core.DispatchRules.ReturnLoad;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

/** Inline editor shared by local and terminal screens. Only the three control rows switch pages. */
public final class SchedulePanel {
    @FunctionalInterface
    public interface Buttons {
        Button create(int x, int y, int width, int height, Component label, Button.OnPress action);
    }

    @FunctionalInterface
    public interface Text {
        void draw(String value, int x, int y, int width, int color);
    }

    private static final String PREFIX = "gui.trera.schedule.";
    private static final int LABEL = 0xFF253746;
    private final boolean energy;
    private final List<AbstractWidget> regular;
    private final List<AbstractWidget> editor = new ArrayList<>();
    private final Consumer<String> send;
    private final Runnable blur;
    private final Button toggle;
    private final Button mode;
    private final Button pickup;
    private final Button save;
    private final EditBox first;
    private final EditBox second;
    private final EditBox interval;
    private DispatchRules current;
    private Mode selected;
    private ReturnLoad load;
    private boolean editing;
    private String firstLabel, secondLabel;
    private int batch, quiet, maxWait, low, high;

    public SchedulePanel(boolean energy, List<AbstractWidget> regular, Buttons buttons,
                         Font font, int left, int top, Consumer<EditBox> register,
                         Runnable blur, Consumer<String> send) {
        this.energy = energy;
        this.regular = regular;
        this.blur = blur;
        this.send = send;
        toggle = buttons.create(8, 216, 82, 13, label("edit"), b -> {
            if (editing) close();
            else open();
        });
        toggle.active = false;
        editor.add(buttons.create(8, 13, 16, 12, Component.literal("<"), b -> cycle(-1)));
        mode = buttons.create(26, 13, 105, 12, label("edit"), b -> cycle(1));
        editor.add(mode);
        editor.add(buttons.create(133, 13, 16, 12, Component.literal(">"), b -> cycle(1)));
        pickup = buttons.create(152, 13, 125, 12, label("pickup.none"), b -> {
            load = switch (load) {
                case NONE -> energy ? ReturnLoad.EMPTY : ReturnLoad.CARGO;
                case EMPTY -> ReturnLoad.WAIT_EMPTY;
                default -> ReturnLoad.NONE;
            };
            updatePickup();
        });
        editor.add(pickup);
        save = buttons.create(280, 13, 67, 12, label("apply"), b -> apply());
        editor.add(save);
        first = field(font, left + 76, top + 28, register);
        second = field(font, left + 190, top + 28, register);
        interval = field(font, left + 304, top + 28, register);
        close();
    }

    private EditBox field(Font font, int x, int y, Consumer<EditBox> register) {
        EditBox box = new EditBox(font, x, y, 42, 12, label("edit"));
        box.setMaxLength(5);
        box.setResponder(s -> {
            if (editing) save.active = valid();
        });
        register.accept(box);
        editor.add(box);
        return box;
    }

    private static Component label(String key) {
        return Component.translatable(PREFIX + key);
    }

    public boolean editing() { return editing; }

    public EditBox focused() {
        if (!editing) return null;
        if (first.visible && first.isFocused()) return first;
        if (second.visible && second.isFocused()) return second;
        return interval.visible && interval.isFocused() ? interval : null;
    }

    /** Polling refreshes the readout, never the unsaved edits. */
    public void sync(String text) {
        current = DispatchRules.decode(text, energy).orElseGet(() -> DispatchRules.defaults(energy));
        toggle.active = true;
        if (!editing) updateToggle();
    }

    private void updateToggle() {
        toggle.setMessage(current == null ? label("edit") : Component.translatable(PREFIX + "button",
                Component.translatable(current.mode().key(energy))));
    }

    private void open() {
        if (current == null) return;
        blur.run();
        regular.forEach(w -> w.visible = false);
        editor.forEach(w -> w.visible = true);
        toggle.setMessage(label("cancel"));
        selected = current.mode();
        load = current.pickup();
        batch = current.batch();
        quiet = current.quietSeconds();
        maxWait = current.maxWaitSeconds();
        low = current.low();
        high = current.high();
        interval.setValue(String.valueOf(current.intervalSeconds()));
        editing = true;
        refresh();
    }

    public void close() {
        if (editing) blur.run();
        editing = false;
        regular.forEach(w -> w.visible = true);
        editor.forEach(w -> w.visible = false);
        updateToggle();
    }

    private void remember() {
        if (selected == Mode.COUNT || selected == Mode.STACKS) batch = number(first);
        if (selected == Mode.QUIET) quiet = number(first);
        if (selected.canTimeout()) maxWait = number(second);
        if (selected == Mode.RESTOCK) {
            low = number(first);
            high = number(second);
        }
    }

    private void cycle(int delta) {
        blur.run();
        if (valid()) remember();
        if (number(interval) < 1 || number(interval) > 3600) interval.setValue(String.valueOf(current.intervalSeconds()));
        Mode[] modes = Mode.values();
        do {
            selected = modes[Math.floorMod(selected.ordinal() + delta, modes.length)];
        } while (energy && selected == Mode.STACKS);
        if (selected == Mode.STACKS && batch > 27) batch = 12;
        refresh();
    }

    private void updatePickup() {
        pickup.setMessage(label("pickup." + load.name().toLowerCase(Locale.ROOT)));
    }

    private void refresh() {
        mode.setMessage(Component.translatable(selected.key(energy)));
        updatePickup();
        firstLabel = switch (selected) {
            case RESTOCK -> energy ? "low_power" : "low";
            case COUNT -> energy ? "cells" : "items";
            case STACKS -> "slots";
            case QUIET -> "quiet_time";
            default -> "";
        };
        secondLabel = selected.canTimeout() ? "timeout" :
                selected == Mode.RESTOCK ? (energy ? "high_power" : "high") : "";
        first.visible = !firstLabel.isEmpty();
        second.visible = !secondLabel.isEmpty();
        interval.visible = selected.scheduled();
        first.setValue(String.valueOf(selected == Mode.RESTOCK ? low : selected == Mode.QUIET ? quiet : batch));
        second.setValue(String.valueOf(selected == Mode.RESTOCK ? high : maxWait));
        save.active = valid();
    }

    private static int number(EditBox box) {
        String value = box.getValue();
        return value.matches("[0-9]{1,5}") ? Integer.parseInt(value) : -1;
    }

    private DispatchRules draft() {
        return new DispatchRules(selected, selected == Mode.COUNT || selected == Mode.STACKS ? number(first) : batch,
                selected == Mode.QUIET ? number(first) : quiet, selected.canTimeout() ? number(second) : maxWait,
                number(interval), selected == Mode.RESTOCK ? number(first) : low,
                selected == Mode.RESTOCK ? number(second) : high, load);
    }

    private boolean valid() {
        return draft().valid(energy) && (selected != Mode.STACKS || number(first) <= 27);
    }

    public void apply() {
        if (!editing || !valid()) return;
        send.accept(draft().encode());
        close();
    }

    /** Compact, mode-specific labels. The hint occupies one line in the normal status strip. */
    public void draw(Text text, int mouseX, int mouseY) {
        if (!editing) return;
        if (first.visible) text.draw(label(firstLabel).getString(), 10, 30, 64, LABEL);
        if (second.visible) text.draw(label(secondLabel).getString(), 122, 30, 66, LABEL);
        if (interval.visible) text.draw(label("interval").getString(), 235, 30, 67, LABEL);
        if (!selected.scheduled()) text.draw(label("unchanged").getString(), 10, 30, 335, LABEL);
        String hint = selected == Mode.COUNT && energy ? PREFIX + "cells.hint" : selected.key(energy) + ".hint";
        if (mouseX >= 152 && mouseX < 277 && mouseY >= 13 && mouseY < 25) {
            hint = PREFIX + (energy ? "pair_energy" : "pair");
        } else if (mouseY >= 27 && mouseY < 41 && mouseX >= 235 && interval.visible) {
            hint = PREFIX + "interval.hint";
        } else if (second.visible && selected.canTimeout() && mouseY >= 27 && mouseY < 41 && mouseX >= 120) {
            hint = PREFIX + "timeout.hint";
        }
        if (!save.active) {
            hint = PREFIX + "invalid";
            if (number(interval) < 1 || number(interval) > 3600) hint = PREFIX + "interval.hint";
            else if (selected.canTimeout() && (number(second) < 0 || number(second) > 86400)) hint = PREFIX + "timeout.hint";
            else if (selected == Mode.COUNT && energy) hint = PREFIX + "cells.hint";
            else if (selected != Mode.FULL) hint = selected.key(energy) + ".hint";
        }
        text.draw(Component.translatable(hint).getString(), 11, 44, 333,
                save.active ? 0xFF85EBFF : 0xFFFFB56C);
    }

    public String status(String key, int progress, int seconds) {
        String text = Component.translatable(key).getString();
        if (!key.startsWith("status.trera.schedule.") || current == null) return text;
        if (key.endsWith(".batch")) {
            text += " " + progress;
            if (current.mode() != Mode.FULL) text += "/" + current.batch();
        }
        if (seconds >= 0 && (key.endsWith(".batch") || key.endsWith(".quiet") || key.endsWith(".interval"))) {
            text += "  " + seconds + "s";
        }
        return text;
    }
}
