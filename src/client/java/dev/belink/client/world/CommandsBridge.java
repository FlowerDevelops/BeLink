package dev.belink.client.world;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.belink.BeLink;
import dev.belink.net.BedrockConnectionManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.commands.SuggestionBox;
import net.minecraft.commands.suggestions.SuggestionContext;
import org.cloudburstmc.protocol.bedrock.data.command.CommandData;
import org.cloudburstmc.protocol.bedrock.packet.AvailableCommandsPacket;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * Gives the fake {@link ClientPacketListener} a working Brigadier
 * suggestion box. Vanilla builds it from the server's commands packet
 * during login; without it, {@code sendCommand} and chat suggestions NPE
 * on the null {@code commandSuggestions} field ("CommandBrigadier is
 * null"), so no commands can ever be typed in the bridge world.
 *
 * <p>At world creation an EMPTY box is installed immediately; when the
 * Bedrock server's {@link AvailableCommandsPacket} arrives, the box is
 * rebuilt with one literal per advertised command (plus aliases), each
 * accepting a greedy-string argument so any arguments parse and execution
 * reaches {@code ChatCommandBridge} through the discard connection.
 * Typed per-parameter suggestions are deferred (v1).</p>
 */
public final class CommandsBridge implements BedrockConnectionManager.Listener {

	public void register(BedrockConnectionManager manager) {
		manager.addListener(this);
	}

	/** Node inspector for synthetic commands packets: everything executable, nothing restricted. */
	private static final net.minecraft.network.protocol.game.ClientboundCommandsPacket.NodeInspector<SuggestionContext> INSPECTOR =
		new net.minecraft.network.protocol.game.ClientboundCommandsPacket.NodeInspector<>() {
			@Override
			public boolean isExecutable(com.mojang.brigadier.tree.CommandNode<? extends SuggestionContext> node) {
				return node.getCommand() != null;
			}

			@Override
			public boolean isRestricted(com.mojang.brigadier.tree.CommandNode<? extends SuggestionContext> node) {
				return false;
			}
		};

	/**
	 * Installs an empty suggestion box through the real commands-packet
	 * path so chat/command handling (including Fabric's client-command
	 * mixin) initializes exactly like after a Java login. Falls back to
	 * reflectively setting {@link SuggestionBox#EMPTY} if that fails.
	 */
	public static void installEmptySuggestions(ClientPacketListener listener) {
		if (!installViaPacket(listener, new CommandDispatcher<>())) {
			setSuggestionBox(listener, SuggestionBox.EMPTY);
		}
		initFabricClientDispatcher(listener);
	}

	/**
	 * Fabric API's client-command mixin initializes its
	 * {@code ClientCommandInternals.activeDispatcher} only from its
	 * handleLogin injection, which our fake listener never runs — leaving
	 * it null so every {@code sendCommand} NPEs inside Fabric before the
	 * packet can reach the discard connection. Mirror that initialization
	 * (empty dispatcher + finalizeInit) reflectively at world creation.
	 */
	private static void initFabricClientDispatcher(ClientPacketListener listener) {
		try {
			Class<?> internals = Class.forName("net.fabricmc.fabric.impl.command.client.ClientCommandInternals");
			CommandDispatcher<?> dispatcher = new CommandDispatcher<>();
			internals.getMethod("setActiveDispatcher", CommandDispatcher.class)
				.invoke(null, dispatcher);
			Object provider = getFieldValue(listener, "suggestionsProvider");
			if (provider != null) {
				Class<?> sourceType = Class.forName(
					"net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource");
				internals.getMethod("finalizeInit", sourceType).invoke(null, provider);
			}
			BeLink.LOGGER.info("Initialized Fabric client command dispatcher for bridge world");
		} catch (ReflectiveOperationException | LinkageError e) {
			BeLink.LOGGER.warn("Could not initialize Fabric client command dispatcher: {}", e.getMessage());
		}
	}

	private static Object getFieldValue(Object target, String fieldName) {
		Class<?> cls = target.getClass();
		while (cls != null) {
			try {
				Field field = cls.getDeclaredField(fieldName);
				field.setAccessible(true);
				return field.get(target);
			} catch (NoSuchFieldException e) {
				cls = cls.getSuperclass();
			} catch (ReflectiveOperationException e) {
				return null;
			}
		}
		return null;
	}

	/** Feeds a synthetic commands packet through the listener's own handler. */
	private static boolean installViaPacket(ClientPacketListener listener,
		CommandDispatcher<SuggestionContext> dispatcher) {
		try {
			var packet = new net.minecraft.network.protocol.game.ClientboundCommandsPacket(
				dispatcher.getRoot(), INSPECTOR);
			listener.handleCommands(packet);
			return true;
		} catch (RuntimeException e) {
			BeLink.LOGGER.warn("Could not install commands packet: {}", e.getMessage());
			return false;
		}
	}

	@Override
	public void onAvailableCommands(AvailableCommandsPacket packet) {
		try {
			if (packet == null || packet.getCommands() == null) {
				return;
			}
			List<String> names = new ArrayList<>();
			for (CommandData command : packet.getCommands()) {
				if (command == null || command.getName() == null || command.getName().isBlank()) {
					continue;
				}
				names.add(command.getName());
				if (command.getAliases() != null && command.getAliases().getValues() != null) {
					names.addAll(command.getAliases().getValues().keySet());
				}
			}
			Minecraft mc = Minecraft.getInstance();
			if (mc == null) {
				return;
			}
			mc.execute(() -> applyCommands(mc, names));
		} catch (RuntimeException e) {
			BeLink.LOGGER.warn("AvailableCommands handling failed: {}", e.getMessage());
		}
	}

	private void applyCommands(Minecraft mc, List<String> names) {
		try {
			ClientPacketListener listener = mc.getConnection();
			if (listener == null) {
				return;
			}
			CommandDispatcher<SuggestionContext> dispatcher = buildDispatcher(names);
			// Route through handleCommands (not reflective field injection):
			// Fabric's client-command mixin keys its active dispatcher off
			// that path — bypassing it leaves activeDispatcher null and
			// sendCommand NPEs inside Fabric's executeCommand.
			if (installViaPacket(listener, dispatcher)) {
				BeLink.LOGGER.info("Installed Brigadier suggestions for {} Bedrock commands", names.size());
			} else {
				SuggestionBox box = newSuggestionBox(dispatcher);
				if (box != null) {
					setSuggestionBox(listener, box);
				}
			}
		} catch (RuntimeException e) {
			BeLink.LOGGER.warn("Could not install command suggestions: {}", e.getMessage());
		}
	}

	private static CommandDispatcher<SuggestionContext> buildDispatcher(List<String> names) {
		CommandDispatcher<SuggestionContext> dispatcher = new CommandDispatcher<>();
		for (String name : names) {
			if (name == null || name.isBlank() || name.contains(" ") || name.contains("/")) {
				continue;
			}
			try {
				dispatcher.register(LiteralArgumentBuilder.<SuggestionContext>literal(name)
					.executes(ctx -> 0)
					.then(com.mojang.brigadier.builder.RequiredArgumentBuilder
						.<SuggestionContext, String>argument("args", StringArgumentType.greedyString())
						.executes(ctx -> 0)));
			} catch (RuntimeException ignored) {
				// Duplicate/invalid literal names are skipped.
			}
		}
		return dispatcher;
	}

	private static SuggestionBox newSuggestionBox(CommandDispatcher<SuggestionContext> dispatcher) {
		try {
			Constructor<SuggestionBox> ctor = SuggestionBox.class.getDeclaredConstructor(CommandDispatcher.class);
			ctor.setAccessible(true);
			return ctor.newInstance(dispatcher);
		} catch (ReflectiveOperationException e) {
			BeLink.LOGGER.warn("Could not construct SuggestionBox: {}", e.getMessage());
			return null;
		}
	}

	private static boolean setSuggestionBox(ClientPacketListener listener, SuggestionBox box) {
		Class<?> cls = listener.getClass();
		while (cls != null) {
			try {
				Field field = cls.getDeclaredField("commandSuggestions");
				field.setAccessible(true);
				field.set(listener, box);
				return true;
			} catch (NoSuchFieldException e) {
				cls = cls.getSuperclass();
			} catch (ReflectiveOperationException e) {
				BeLink.LOGGER.warn("Could not set commandSuggestions on fake listener: {}", e.getMessage());
				return false;
			}
		}
		BeLink.LOGGER.warn("commandSuggestions field not found on fake listener");
		return false;
	}
}
