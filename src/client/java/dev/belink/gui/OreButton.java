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
 * A button rendered pixel-for-pixel in Bedrock's <b>Ore UI</b> style.
 *
 * <p>Instead of approximating the look with flat fills, this draws the actual
 * Ore UI button tiles (see {@link OreTiles}): each state (elevated default /
 * hovered / focused / pressed) of each variant (primary green, secondary
 * light, neutral dark) is rendered as a 9-slice from the same small tile
 * Bedrock stretches — dark frame, highlight/edge slices, the flat centre
 * face colour, and on elevated tiles the mid row + thick bottom shadow
 * band. Slice thicknesses were measured from rendered Ore buttons
 * (2px top/left/right, 4px bottom on elevated tiles; focused tiles add a
 * white outer frame). Corners are square, exactly as in the source tiles.</p>
 *
 * <p>Tile colours sampled from Mojang's Ore UI textures as hosted on the
 * Minecraft Wiki (Ore UI / Development Gallery references). Original
 * rendering code; not affiliated with Mojang.</p>
 */
public final class OreButton extends AbstractButton {
	public enum Variant {
		PRIMARY,
		SECONDARY,
		NEUTRAL
	}

	private static final int TEXT_ON_DARK = 0xFFFFFFFF;
	private static final int TEXT_ON_SECONDARY = 0xFF1E1E1F;
	private static final int TEXT_DISABLED = 0xFF58585A;

	/** Optional button icons are 256x256 textures. */
	private static final int ICON_TEXTURE_SIZE = 256;

	private Variant variant;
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

	public void setVariant(Variant variant) {
		this.variant = Objects.requireNonNull(variant);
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

	/** A tile plus its 9-slice borders, in tile pixels (measured from rendered Ore buttons). */
	private record TileChoice(int[][] tile, int sliceLeft, int sliceTop, int sliceRight, int sliceBottom) {
		static TileChoice elevated(int[][] tile) {
			// 5x7 tile: 2px top/left/right slices (frame + highlight/edge),
			// 4px bottom slice (mid row + shadow band + frame); centre pixel stretched.
			return new TileChoice(tile, 2, 2, 2, 4);
		}

		static TileChoice focused(int[][] tile) {
			// 7x9 tile: white frame + black frame + edge slices.
			return new TileChoice(tile, 3, 3, 3, 5);
		}

		static TileChoice pressed(int[][] tile) {
			// 5x5 tile: no shadow band when pressed.
			return new TileChoice(tile, 2, 2, 2, 2);
		}
	}

	private TileChoice tileForState() {
		if (!active) {
			// 3x5 elevated-disabled tile: 1px sides, 2px top/bottom slices.
			return new TileChoice(OreTiles.DISABLED_ELEVATED, 1, 2, 1, 2);
		}
		if (pressed) {
			return TileChoice.pressed(switch (variant) {
				case PRIMARY -> OreTiles.PRIMARY_PRESSED;
				case SECONDARY -> OreTiles.SECONDARY_PRESSED;
				case NEUTRAL -> OreTiles.NEUTRAL_PRESSED;
			});
		}
		if (isFocused()) {
			return TileChoice.focused(switch (variant) {
				case PRIMARY -> OreTiles.PRIMARY_FOCUSED;
				case SECONDARY -> OreTiles.SECONDARY_FOCUSED;
				case NEUTRAL -> OreTiles.NEUTRAL_FOCUSED;
			});
		}
		if (isHovered()) {
			return TileChoice.elevated(switch (variant) {
				case PRIMARY -> OreTiles.PRIMARY_HOVERED;
				case SECONDARY -> OreTiles.SECONDARY_HOVERED;
				case NEUTRAL -> OreTiles.NEUTRAL_HOVERED;
			});
		}
		return TileChoice.elevated(switch (variant) {
			case PRIMARY -> OreTiles.PRIMARY_DEFAULT;
			case SECONDARY -> OreTiles.SECONDARY_DEFAULT;
			case NEUTRAL -> OreTiles.NEUTRAL_DEFAULT;
		});
	}

	@Override
	protected void extractContents(GuiGraphicsExtractor graphics) {
		TileChoice choice = tileForState();
		drawTile9Slice(graphics, choice.tile(), choice.sliceLeft(), choice.sliceTop(),
			choice.sliceRight(), choice.sliceBottom(), getX(), getY(), getWidth(), getHeight());

		int textColor;
		boolean textShadow;
		if (!active) {
			textColor = TEXT_DISABLED;
			textShadow = false;
		} else if (variant == Variant.SECONDARY) {
			textColor = TEXT_ON_SECONDARY;
			textShadow = false;
		} else {
			textColor = TEXT_ON_DARK;
			textShadow = true;
		}

		Font font = Minecraft.getInstance().font;
		int textWidth = font.width(message);
		int iconSize = icon != null ? 16 : 0;
		int gap = icon != null ? 4 : 0;
		int totalWidth = textWidth + iconSize + gap;
		int startX = getX() + (getWidth() - totalWidth) / 2;
		int centerY = getY() + (getHeight() - 9) / 2;

		if (icon != null) {
			graphics.blit(GuiPipeline.TEXTURED, icon, startX, getY() + (getHeight() - iconSize) / 2,
				0.0f, 0.0f, iconSize, iconSize, ICON_TEXTURE_SIZE, ICON_TEXTURE_SIZE);
		}
		graphics.text(font, message, startX + iconSize + gap, centerY, textColor, textShadow);
	}

	/**
	 * Draws a tile stretched to the destination rect the way Bedrock's
	 * 9-slice does: the slice pixels on each side are mapped 1:1 (in GUI
	 * pixels, so a 2px tile slice stays 2px), the centre region is stretched
	 * nearest-neighbour. Rows are run-length grouped by source colour, so
	 * this costs a handful of fills per row regardless of button width.
	 */
	static void drawTile9Slice(GuiGraphicsExtractor graphics, int[][] tile,
		int sliceLeft, int sliceTop, int sliceRight, int sliceBottom,
		int x, int y, int width, int height) {
		int srcH = tile.length;
		int srcW = tile[0].length;
		int centerSrcW = srcW - sliceLeft - sliceRight;
		int centerSrcH = srcH - sliceTop - sliceBottom;
		int centerDstW = width - sliceLeft - sliceRight;
		int centerDstH = height - sliceTop - sliceBottom;
		if (centerDstW <= 0 || centerDstH <= 0 || centerSrcW <= 0 || centerSrcH <= 0) {
			graphics.fill(x, y, x + width, y + height, tile[srcH / 2][srcW / 2]);
			return;
		}
		for (int dy = 0; dy < height; dy++) {
			int srcRow = srcIndex(dy, sliceTop, sliceBottom, centerSrcH, centerDstH, srcH);
			int runStart = 0;
			int runColor = tile[srcRow][srcIndex(0, sliceLeft, sliceRight, centerSrcW, centerDstW, srcW)];
			for (int dx = 1; dx <= width; dx++) {
				int color = dx < width
					? tile[srcRow][srcIndex(dx, sliceLeft, sliceRight, centerSrcW, centerDstW, srcW)] : 0;
				if (dx == width || color != runColor) {
					graphics.fill(x + runStart, y + dy, x + dx, y + dy + 1, runColor);
					runStart = dx;
					runColor = color;
				}
			}
		}
	}

	private static int srcIndex(int dst, int sliceStart, int sliceEnd, int centerSrc, int centerDst, int srcSize) {
		if (dst < sliceStart) {
			return dst;
		}
		if (dst >= sliceStart + centerDst) {
			return srcSize - sliceEnd + (dst - (sliceStart + centerDst));
		}
		return sliceStart + (dst - sliceStart) * centerSrc / centerDst;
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
