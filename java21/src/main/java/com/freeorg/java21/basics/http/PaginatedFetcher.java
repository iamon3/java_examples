package com.freeorg.java21.basics.http;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches all pages of a paginated GET API using only the JDK (Java 11+).
 * Each page's raw JSON body is collected; parse them however you like afterwards.
 *
 * Two common pagination styles are shown:
 *   1. Page-number based : ?page=N&size=S  (stops via totalPages, or an empty page)
 *   2. Next-link/cursor  : response contains "next": "<url or cursor>" (null/absent = last page)
 *
 * Adjust the constants / regexes to match your API's response shape.
 */
public class PaginatedFetcher {

    // ---- Adjust to your API ----
    private static final String PAGE_PARAM = "page";
    private static final String SIZE_PARAM = "size";
    private static final int PAGE_SIZE = 100;
    private static final int FIRST_PAGE = 1;           // some APIs start at 0
    private static final int MAX_PAGES = 10_000;       // safety cap against infinite loops

    // e.g. {"totalPages": 12, ...}
    private static final Pattern TOTAL_PAGES = Pattern.compile("\"totalPages\"\\s*:\\s*(\\d+)");
    // Name of the array holding the items, e.g. {"data": [ ... ]}. Use null if the response is a bare array.
    private static final String ARRAY_FIELD = "data";
    // Empty page, e.g. {"data": []} or a bare []
    private static final Pattern EMPTY_ARRAY = Pattern.compile(
            ARRAY_FIELD == null ? "^\\s*\\[\\s*\\]\\s*$" : "\"" + ARRAY_FIELD + "\"\\s*:\\s*\\[\\s*\\]");
    // e.g. {"next": "https://api.example.com/items?cursor=abc"}  (null => no match => stop)
    private static final Pattern NEXT = Pattern.compile("\"next\"\\s*:\\s*\"([^\"]+)\"");
    // ----------------------------

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** Style 1: page-number pagination. */
    public static List<String> fetchAllByPageNumber(String baseUrl) throws IOException, InterruptedException {
        List<String> pages = new ArrayList<>();
        String sep = baseUrl.contains("?") ? "&" : "?";
        int page = FIRST_PAGE;
        Integer totalPages = null;

        while (pages.size() < MAX_PAGES) {
            String url = baseUrl + sep + PAGE_PARAM + "=" + page + "&" + SIZE_PARAM + "=" + PAGE_SIZE;
            String body = get(url);

            if (EMPTY_ARRAY.matcher(body).find()) break;                       // empty page -> done
            if (!pages.isEmpty() && body.equals(pages.get(pages.size() - 1))) break; // API repeats last page
            pages.add(body);

            // Optional: use totalPages if the API happens to provide it
            if (totalPages == null) {
                Matcher m = TOTAL_PAGES.matcher(body);
                if (m.find()) totalPages = Integer.parseInt(m.group(1));
            }
            if (totalPages != null && page >= totalPages - 1 + FIRST_PAGE) break;

            // Unknown total: a page with fewer items than requested must be the last one
            int items = countItems(body);
            if (items >= 0 && items < PAGE_SIZE) break;

            page++;
        }
        return pages;
    }

    /**
     * Counts the objects directly inside the items array, without a JSON library.
     * ARRAY_FIELD = null means the response itself is a bare array: [ {...}, {...} ].
     * Returns -1 if the array can't be located (then the other stop conditions apply).
     */
    private static int countItems(String body) {
        int i;
        if (ARRAY_FIELD == null) {
            i = body.indexOf('[');
        } else {
            Matcher m = Pattern.compile("\"" + Pattern.quote(ARRAY_FIELD) + "\"\\s*:\\s*\\[").matcher(body);
            if (!m.find()) return -1;
            i = m.end() - 1;
        }
        if (i < 0) return -1;

        int depth = 0, count = 0;
        boolean inString = false;
        for (; i < body.length(); i++) {
            char c = body.charAt(i);
            if (inString) {
                if (c == '\\') i++;                 // skip escaped char
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '[' || c == '{') {
                if (c == '{' && depth == 1) count++; // object directly inside the array
                depth++;
            } else if (c == ']' || c == '}') {
                depth--;
                if (depth == 0) break;               // end of the items array
            }
        }
        return count;
    }

    /** Style 2: follow "next" link / cursor until it is missing. */
    public static List<String> fetchAllByNextLink(String firstUrl) throws IOException, InterruptedException {
        List<String> pages = new ArrayList<>();
        String url = firstUrl;

        while (url != null && pages.size() < MAX_PAGES) {
            String body = get(url);
            pages.add(body);

            Matcher m = NEXT.matcher(body);
            // If "next" is a bare cursor token rather than a full URL, build the URL here instead.
            url = m.find() ? m.group(1).replace("\\u0026", "&").replace("\\/", "/") : null;
        }
        return pages;
    }

    /** GET with simple retry/backoff on 429 and 5xx. */
    private static String get(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                // .header("Authorization", "Bearer " + token)
                .GET()
                .build();

        int maxAttempts = 4;
        for (int attempt = 1; ; attempt++) {
            try {
                HttpResponse<String> resp = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
                int sc = resp.statusCode();
                if (sc >= 200 && sc < 300) return resp.body();

                boolean retryable = sc == 429 || sc >= 500;
                if (!retryable || attempt == maxAttempts) {
                    throw new IOException("GET " + url + " failed: HTTP " + sc + " " + resp.body());
                }
            } catch (IOException e) {
                if (attempt == maxAttempts) throw e;
            }
            Thread.sleep(500L * (1L << (attempt - 1)));   // 0.5s, 1s, 2s ...
        }
    }

    public static void main(String[] args) throws Exception {
        String baseUrl = args.length > 0 ? args[0] : "https://api.example.com/items";

        List<String> pages = fetchAllByPageNumber(baseUrl);
        // List<String> pages = fetchAllByNextLink(baseUrl);

        System.out.println("Fetched " + pages.size() + " pages");
        for (int i = 0; i < pages.size(); i++) {
            System.out.println("Page " + (i + FIRST_PAGE) + " length: " + pages.get(i).length());
        }
    }
}