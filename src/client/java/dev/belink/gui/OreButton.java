package dev.belink.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.Objects;

/**
 * A button drawn in the style of Bedrock's <b>Ore UI</b> design system:
 * near-rectangular with a thin dark border, a lighter top highlight edge
 * and a darker bottom shadow band ("elevated"), plus hover / pressed /
 * focused / disabled states.
 *
 * <p>Variants follow the Ore tokens: <em>primary</em> is green with white
 * text, <em>secondary</em> is light grey with dark text. Use primary for the
 * one main action on a screen and secondary for everything else.</p>
 *
 * <p>Styling recreated from Mojang's Ore UI design system as documented and
 * pictured on the Minecraft Wiki (<i>Ore UI</i> / <i>Development Gallery</i>),
 * with colours from the public Ore token palette. Original code; not
 * affiliated with Mojang.</p>
 */
public final class OreButton extends AbstractButton {
	public enum Variant {
		PRIMARY,
		SECONDARY
	}

	// Ore UI colour tokens (green / grey scales).
	private static final int PRIMARY_BG = 0xFF3C8527;          // green-50
	private static final int PRIMARY_BG_HOVER = 0xFF52A535;    // green-40
	private static final int PRIMARY_BG_PRESSED = 0xFF2A641C;  // green-60
	private static final int PRIMARY_HIGHLIGHT = 0xFF639B52;
	private static final int PRIMARY_SHADOW = 0xFF1D4D13;      // green-70

	private static final int SECONDARY_BG = 0xFFD0D1D4;        // grey-30
	private static final int SECONDARY_BG_HOVER = 0xFFF4F6F9;  // grey-10
	private static final int SECONDARY_BG_PRESSED = 0xFFB1B2B5; // grey-40
	private static final int SECONDARY_HIGHLIGHT = 0xFFE3E6E9;
	private static final int SECONDARY_SHADOW = 0xFF58585A;    // grey-60

	private static final int DISABLED_BG = 0xFF48494A;         // grey-70
	private static final int DISABLED_BG_SECONDARY = 0xFF313233; // grey-80
	private static final int TEXT_ON_PRIMARY = 0xFFFFFFFF;
	private static final int TEXT_ON_SECONDARY = 0xFF1E1E1F;   // grey-100
	private static final int TEXT_DISABLED = 0xFF8C8D90;       // grey-50

	private static final int PRIMARY_BORDER = 0xFF1D4D13;     // green-70
	private static final int SECONDARY_BORDER = 0xFF58585A;  // grey-60
	private static final int DISABLED_BORDER = 0xFF242425;   // grey-90

	private static final int CORNER_RADIUS = 3;
	/** Icons for OreButton are the 256x256 BeLink logo texture. */
	private static final int ICON_TEXTURE_SIZE = 256;

	private final Variant variant;
	private final Runnable onPressAction;
	private final Identifier icon;
	private boolean pressed;

	public OreButton(int x, int y, int width, int height, Component message,
		Variant variant, Runnable onPressAction) {
		this(x, y, width, height, message, variant, null, onPressAction);
	}

	public OreButton(int x, int y, int width, int height, Component message,
		Variant variant, Identifier icon, Runnable onPressAction) {
		super(x, y, width, height, message);
		this.variant = Objects.requireNonNull(variant);
		this.icon = icon;
		this.onPressAction = Objects.requireNonNull(onPressAction);
	}

	@Override
	public void onPress(InputWithModifiers input) {
		if (active) {
			onPressAction.run();
		}
	}

	@Override
	public void onClick(MouseButtonEvent event, boolean doubleClick) {
		pressed = true;
		super.onClick(event, doubleClick);
	}

	@Override
	public void onRelease(MouseButtonEvent event) {
		pressed = false;
		super.onRelease(event);
	}

	@Override
	protected void extractContents(GuiGraphicsExtractor graphics) {
		boolean enabled = active;
		boolean hovered = enabled && isHovered();
		boolean isPressed = enabled && pressed;

		int bg;
		int highlight;
		int shadow;
		int border;
		int textColor;
		if (!enabled) {
			bg = variant == Variant.PRIMARY ? DISABLED_BG : DISABLED_BG_SECONDARY;
			highlight = bg;
			shadow = bg;
			border = DISABLED_BORDER;
			textColor = TEXT_DISABLED;
		} else if (variant == Variant.PRIMARY) {
			bg = isPressed ? PRIMARY_BG_PRESSED : hovered ? PRIMARY_BG_HOVER : PRIMARY_BG;
			highlight = PRIMARY_HIGHLIGHT;
			shadow = PRIMARY_SHADOW;
			border = PRIMARY_BORDER;
			textColor = TEXT_ON_PRIMARY;
		} else {
			bg = isPressed ? SECONDARY_BG_PRESSED : hovered ? SECONDARY_BG_HOVER : SECONDARY_BG;
			highlight = SECONDARY_HIGHLIGHT;
			shadow = SECONDARY_SHADOW;
			border = SECONDARY_BORDER;
			textColor = TEXT_ON_SECONDARY;
		}

		int x = getX();
		int y = getY();
		int w = getWidth();
		int h = getHeight();

		if (isFocused()) {
			// Ore focus ring: white outline just outside the button.
			fillRounded(graphics, x - 1, y - 1, w + 2, h + 2, CORNER_RADIUS + 1, 0xFFFFFFFF);
		}
		// Dark 1px border (as in the gallery screenshots), then the face inset by 1px.
		fillRounded(graphics, x, y, w, h, CORNER_RADIUS, border);
		fillRounded(graphics, x + 1, y + 1, w - 2, h - 2, Math.max(0, CORNER_RADIUS - 1), bg);
		if (enabled) {
			// Top highlight edge and the thicker bottom shadow band of the
			// "elevated" Ore buttons (skipped when pressed, which reads as
			// the button sinking in).
			if (!isPressed) {
				graphics.fill(x + CORNER_RADIUS + 1, y + 2, x + w - CORNER_RADIUS - 1, y + 3, highlight);
			}
			graphics.fill(x + CORNER_RADIUS + 1, y + h - 4, x + w - CORNER_RADIUS - 1, y + h - 2, shadow);
		}

		int contentShift = isPressed ? 1 : 0;
		Font font = Minecraft.getInstance().font;
		int textWidth = font.width(message);
		int iconSize = icon != null ? 16 : 0;
		int gap = icon != null ? 4 : 0;
		int totalWidth = textWidth + iconSize + gap;
		int startX = x + (w - totalWidth) / 2;
		int centerY = y + (h - 9) / 2 + contentShift;

		if (icon != null) {
			graphics.blit(GuiPipeline.TEXTURED, icon, startX, y + (h - iconSize) / 2 + contentShift,
				0.0f, 0.0f, iconSize, iconSize, ICON_TEXTURE_SIZE, ICON_TEXTURE_SIZE);
		}
		graphics.text(font, message, startX + iconSize + gap, centerY, textColor, true);
	}

	@Override
	protected void updateWidgetNarration(NarrationElementOutput output) {
		defaultButtonNarrationText(output);
	}

	/**
	 * Fills a rounded rectangle one scanline at a time. Colours are ARGB.
	 * Shared with {@link BeLinkScreen} for its panel background.
	 */
	public static void fillRounded(GuiGraphicsExtractor graphics, int x, int y, int width, int height,
		int radius, int color) {
		if (width <= 0 || height <= 0) {
			return;
		}
		int r = Math.max(0, Math.min(radius, Math.min(width, height) / 2));
		for (int row = 0; row < height; row++) {
			int inset = 0;
			if (r > 0) {
				int fromTop = row;
				int fromBottom = height - 1 - row;
				int edge = Math.min(fromTop, fromBottom);
				if (edge < r) {
					double dy = r - edge;
					inset = (int) Math.ceil(r - Math.sqrt(Math.max(0.0, r * r - dy * dy)));
				}
			}
			graphics.fill(x + inset, y + row, x + width - inset, y + row + 1, color);
		}
	}
}
