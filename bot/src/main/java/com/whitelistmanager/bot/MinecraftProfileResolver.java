package com.whitelistmanager.bot;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MinecraftProfileResolver {
    private static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Pattern ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F]{32})\"");
    private static final Pattern NAME_RESPONSE_PATTERN = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");

    private final HttpClient client;

    public MinecraftProfileResolver() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build());
    }

    MinecraftProfileResolver(HttpClient client) {
        this.client = client;
    }

    public static boolean isValidName(String minecraftName) {
        return minecraftName != null && NAME_PATTERN.matcher(minecraftName.trim()).matches();
    }

    public Optional<MinecraftProfile> resolve(String minecraftName) throws Exception {
        if (minecraftName == null) {
            return Optional.empty();
        }
        String name = minecraftName.trim();
        if (!isValidName(name)) {
            return Optional.empty();
        }

        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("https://api.mojang.com/users/profiles/minecraft/" + name))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            return Optional.empty();
        }

        Matcher idMatcher = ID_PATTERN.matcher(response.body());
        Matcher nameMatcher = NAME_RESPONSE_PATTERN.matcher(response.body());
        if (!idMatcher.find() || !nameMatcher.find()) {
            return Optional.empty();
        }

        String uuidHex = idMatcher.group(1).toLowerCase(Locale.ROOT);
        String canonicalUuid = uuidHex.substring(0, 8) + "-" + uuidHex.substring(8, 12) + "-"
                + uuidHex.substring(12, 16) + "-" + uuidHex.substring(16, 20) + "-" + uuidHex.substring(20);
        return Optional.of(new MinecraftProfile(nameMatcher.group(1), canonicalUuid));
    }

    public record MinecraftProfile(String name, String uuid) {
    }
}
