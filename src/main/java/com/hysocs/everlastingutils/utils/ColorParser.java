package com.hysocs.everlastingutils.utils;

import com.hypixel.hytale.protocol.MaybeBool;
import com.hypixel.hytale.server.core.Message;

import java.util.HashMap;
import java.util.Map;

public class ColorParser {

    private static final Map<Character, String> HEX_MAP = new HashMap<>();

    static {
        // Minecraft Color Codes -> Hex
        HEX_MAP.put('0', "#000000"); // Black
        HEX_MAP.put('1', "#0000AA"); // Dark Blue
        HEX_MAP.put('2', "#00AA00"); // Dark Green
        HEX_MAP.put('3', "#00AAAA"); // Dark Aqua
        HEX_MAP.put('4', "#AA0000"); // Dark Red
        HEX_MAP.put('5', "#AA00AA"); // Dark Purple
        HEX_MAP.put('6', "#FFAA00"); // Gold
        HEX_MAP.put('7', "#AAAAAA"); // Gray
        HEX_MAP.put('8', "#555555"); // Dark Gray
        HEX_MAP.put('9', "#5555FF"); // Blue
        HEX_MAP.put('a', "#55FF55"); // Green
        HEX_MAP.put('b', "#55FFFF"); // Aqua
        HEX_MAP.put('c', "#FF5555"); // Red
        HEX_MAP.put('d', "#FF55FF"); // Light Purple
        HEX_MAP.put('e', "#FFFF55"); // Yellow
        HEX_MAP.put('f', "#FFFFFF"); // White
    }

    /**
     * Parses a string containing & codes into a Hytale Message object.
     * Supports colors (&0-9, &a-f) and simple formatting (&l, &o, &n).
     */
    public static Message parse(String input) {
        if (input == null || input.isEmpty()) return Message.empty();

        Message root = Message.empty();
        StringBuilder currentText = new StringBuilder();

        String currentColor = "#FFFFFF"; // Default white
        boolean bold = false;
        boolean italic = false;
        boolean underline = false;

        char[] chars = input.toCharArray();

        for (int i = 0; i < chars.length; i++) {
            char c = chars[i];

            // Check if this is a color code initiator
            if (c == '&' && i + 1 < chars.length) {
                char code = Character.toLowerCase(chars[i + 1]);

                // Flush previous text to message
                if (currentText.length() > 0) {
                    appendPart(root, currentText.toString(), currentColor, bold, italic, underline);
                    currentText.setLength(0); // Clear buffer
                }

                boolean isFormatting = false;

                // Handle Colors
                if (HEX_MAP.containsKey(code)) {
                    currentColor = HEX_MAP.get(code);
                    // Reset formats when color changes (Minecraft behavior)
                    bold = false;
                    italic = false;
                    underline = false;
                }
                // Handle Formatting
                else if (code == 'l') { bold = true; isFormatting = true; }
                else if (code == 'o') { italic = true; isFormatting = true; }
                else if (code == 'n') { underline = true; isFormatting = true; }
                else if (code == 'r') {
                    currentColor = "#FFFFFF";
                    bold = false;
                    italic = false;
                    underline = false;
                }

                i++; // Skip the code character
            } else {
                currentText.append(c);
            }
        }

        // Flush remaining text
        if (currentText.length() > 0) {
            appendPart(root, currentText.toString(), currentColor, bold, italic, underline);
        }

        return root;
    }

    private static void appendPart(Message root, String text, String hexColor, boolean bold, boolean italic, boolean underline) {
        Message part = Message.raw(text).color(hexColor);
        if (bold) part.bold(true);
        if (italic) part.italic(true);

        // Hytale internal access for underline if specific method missing
        // Usually .underlined(true) exists, but based on your shared code logic:
        if (underline) {
            try {
                part.getFormattedMessage().underlined = MaybeBool.True;
            } catch (Exception ignored) {}
        }

        root.insert(part);
    }
}