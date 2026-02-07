package badges.polystirol;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.types.PrefixNode;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.scoreboard.Team;
import net.minecraft.server.MinecraftServer;
import net.minecraft.text.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public class Polystirolbadgesfabric implements ModInitializer {
	public static final String MOD_ID = "polystirol-badges-fabric";
	private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final int PREFIX_PRIORITY = 100;

	private final Map<UUID, CachedBadge> cache = new ConcurrentHashMap<>();
	private final Set<UUID> refreshing = ConcurrentHashMap.newKeySet();
	private LuckPerms luckPerms;
	private HttpClient httpClient;
	private BadgeConfig config;
	private boolean luckPermsMissingLogged = false;

	@Override
	public void onInitialize() {
		loadConfig();
		this.httpClient = HttpClient.newBuilder()
				.connectTimeout(Duration.ofSeconds(config.requestTimeoutSeconds()))
				.build();

		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> handleJoin(handler.getPlayer().getUuid(), server));
		ServerTickEvents.END_SERVER_TICK.register(this::handleTick);
	}

	private void handleJoin(UUID playerUuid, MinecraftServer server) {
		LuckPerms lp = getLuckPerms();
		if (lp == null) return;
		if (!refreshing.add(playerUuid)) return;
		// Принудительно обновляем кэш при перезаходе игрока
		cache.remove(playerUuid);
		getPrefix(playerUuid)
				.thenCompose(prefix -> applyPrefix(lp, playerUuid, prefix, server))
				.exceptionally(ex -> {
					LOGGER.error("Failed to update prefix for {}", playerUuid, ex);
					return null;
				})
				.whenComplete((r, ex) -> refreshing.remove(playerUuid));
	}

	/** Короткий TTL для пустого результата — чтобы быстрее подхватить бэйджик после привязки аккаунта. */
	private static final int EMPTY_CACHE_SECONDS = 60;

	private CompletableFuture<String> getPrefix(UUID uuid) {
		Instant now = Instant.now();
		CachedBadge cached = cache.get(uuid);
		if (cached != null && cached.expiresAt().isAfter(now)) {
			return CompletableFuture.completedFuture(cached.prefix());
		}

		return fetchPrefix(uuid).thenApply(prefix -> {
			String safe = sanitizePrefix(prefix);
			int ttl = (safe == null || safe.isEmpty()) ? EMPTY_CACHE_SECONDS : config.cacheSeconds();
			cache.put(uuid, new CachedBadge(safe, now.plusSeconds(ttl)));
			return safe;
		});
	}

	private CompletableFuture<String> fetchPrefix(UUID uuid) {
		String base = config.baseUrl();
		if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
		String url = base + "/api/v1/badges/minecraft/" + uuid;
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create(url))
				.timeout(Duration.ofSeconds(config.requestTimeoutSeconds()))
				.header("Accept", "application/json")
				.GET()
				.build();

		return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
				.thenApply(response -> {
					if (response.statusCode() >= 200 && response.statusCode() < 300) {
						return parsePrefix(response.body());
					}
					throw new RuntimeException("Backend responded with status " + response.statusCode());
				});
	}

	private String parsePrefix(String body) {
		if (body == null || body.isBlank()) return "";
		String trimmed = body.trim();
		// FastAPI returns JSON "null" when Optional[Badge] is None
		if ("null".equalsIgnoreCase(trimmed)) return "";
		try {
			JsonObject obj = GSON.fromJson(body, JsonObject.class);
			// API sample: { "unicode_char": "…" }
			if (obj != null) {
				if (obj.has("unicode_char")) {
					if (obj.get("unicode_char").isJsonNull()) return "";
					return decodeUnicodeChar(obj.get("unicode_char").getAsString());
				}
				// legacy field compatibility
				if (obj.has("prefix")) {
					if (obj.get("prefix").isJsonNull()) return "";
					return obj.get("prefix").getAsString();
				}
			}
		} catch (JsonSyntaxException ignored) {
			// fall back to raw body
		}
		// пустой объект или нераспознанный формат — без бэйджика
		return "";
	}

	/**
	 * LuckPerms stores prefix nodes as permission strings with a hard 200-char limit.
	 * Keep a margin for "prefix.<priority>." and truncate overly long values.
	 */
	private String sanitizePrefix(String prefix) {
		if (prefix == null) return "";
		String trimmed = prefix.trim();
		int maxLen = 180; // 200 - "prefix.<priority>." (~20 chars worst-case) -> safe margin
		if (trimmed.length() > maxLen) {
			LOGGER.warn("Prefix too long ({} chars), truncating to {}", trimmed.length(), maxLen);
			return trimmed.substring(0, maxLen);
		}
		return trimmed;
	}

	/**
	 * Backend sends unicode code (e.g. "E005" or "U+1F4A9") – convert to actual character.
	 * If parsing fails, return original string.
	 */
	private String decodeUnicodeChar(String value) {
		if (value == null) return "";
		String v = value.trim();
		try {
			if (v.startsWith("U+") || v.startsWith("u+")) {
				v = v.substring(2);
			} else if (v.startsWith("\\u") || v.startsWith("\\U")) {
				v = v.substring(2);
			} else if (v.startsWith("0x") || v.startsWith("0X")) {
				v = v.substring(2);
			}
			if (v.matches("^[0-9A-Fa-f]{4,6}$")) {
				int codepoint = Integer.parseInt(v, 16);
				return new String(Character.toChars(codepoint));
			}
		} catch (Exception ignored) {
			// fall through to raw
		}
		return value;
	}

	private CompletableFuture<Void> applyPrefix(LuckPerms lp, UUID uuid, String prefix, MinecraftServer server) {
		return lp.getUserManager().modifyUser(uuid, user -> {
			// Remove existing prefixes at our priority to avoid stacking duplicates.
			user.data().toCollection().stream()
					.filter(node -> node instanceof PrefixNode)
					.filter(node -> ((PrefixNode) node).getPriority() == PREFIX_PRIORITY)
					.forEach(user.data()::remove);
			if (prefix != null && !prefix.isEmpty()) {
				user.data().add(PrefixNode.builder(prefix, PREFIX_PRIORITY).build());
			}
		}).thenAccept(user -> {
			updateScoreboardPrefix(server, uuid, prefix);
			LOGGER.info("Updated prefix for {} to '{}'", uuid, prefix);
		});
	}

	private void loadConfig() {
		Path configPath = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + ".json");
		try {
			if (Files.notExists(configPath)) {
				config = BadgeConfig.defaultConfig();
				saveConfig(configPath, config);
				LOGGER.info("Created default config at {}", configPath.toAbsolutePath());
			} else {
				config = GSON.fromJson(Files.readString(configPath), BadgeConfig.class);
				if (config == null) {
					config = BadgeConfig.defaultConfig();
					LOGGER.warn("Config was empty or invalid, using defaults.");
				}
			}
		} catch (IOException e) {
			LOGGER.error("Failed to load config, using defaults", e);
			config = BadgeConfig.defaultConfig();
		}
	}

	private void saveConfig(Path path, BadgeConfig cfg) {
		try {
			Files.createDirectories(path.getParent());
			Files.writeString(path, GSON.toJson(cfg));
		} catch (IOException e) {
			LOGGER.error("Failed to write config {}", path.toAbsolutePath(), e);
		}
	}

	private record BadgeConfig(String baseUrl, int cacheSeconds, int requestTimeoutSeconds) {
		static BadgeConfig defaultConfig() {
			return new BadgeConfig("https://example.com", 300, 5);
		}
	}

	private record CachedBadge(String prefix, Instant expiresAt) {}
	
	private void handleTick(net.minecraft.server.MinecraftServer server) {
		LuckPerms lp = getLuckPerms();
		if (lp == null) return;
		server.getPlayerManager().getPlayerList().forEach(player -> {
			UUID uuid = player.getUuid();
			CachedBadge cached = cache.get(uuid);
			if ((cached == null || cached.expiresAt().isBefore(Instant.now())) && refreshing.add(uuid)) {
				getPrefix(uuid)
						.thenCompose(prefix -> applyPrefix(lp, uuid, prefix, server))
						.exceptionally(ex -> {
							LOGGER.error("Failed to refresh prefix for {}", uuid, ex);
							return null;
						})
						.whenComplete((r, ex) -> refreshing.remove(uuid));
			}
		});
	}

	private LuckPerms getLuckPerms() {
		if (luckPerms != null) return luckPerms;
		try {
			luckPerms = LuckPermsProvider.get();
			LOGGER.info("LuckPerms detected, badge prefixes enabled.");
		} catch (IllegalStateException e) {
			if (!luckPermsMissingLogged) {
				LOGGER.warn("LuckPerms not yet loaded; badge prefixes will activate once it is available.");
				luckPermsMissingLogged = true;
			}
			return null;
		}
		return luckPerms;
	}

	private void updateScoreboardPrefix(MinecraftServer server, UUID uuid, String prefix) {
		if (server == null) return;
		Scoreboard scoreboard = server.getScoreboard();
		String teamName = "b" + uuid.toString().replace("-", "").substring(0, 15); // max team name length 16

		Team team = scoreboard.getTeam(teamName);
		if (prefix == null || prefix.isEmpty()) {
			if (team != null) {
				scoreboard.removeTeam(team);
			}
			return;
		}

		if (team == null) {
			team = scoreboard.addTeam(teamName);
		}
		team.setPrefix(Text.literal(prefix));

		var player = server.getPlayerManager().getPlayer(uuid);
		if (player == null) return;
		String entry = player.getName().getString();
		Team current = scoreboard.getScoreHolderTeam(entry);
		if (current != team) {
			scoreboard.addScoreHolderToTeam(entry, team);
		}
	}
}
