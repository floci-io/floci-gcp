package io.floci.gcp.services.gcs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GcsSignedUrlCanonicalRequestTest {

    @Test
    void escapesSymbolsInPaths() {
        assertEquals("/b/a%2Bb.txt", GcsSignedUrlCanonicalRequest.path("/b/a+b.txt"));
        assertEquals("/b/a%3Db%24c.txt", GcsSignedUrlCanonicalRequest.path("/b/a=b$c.txt"));
        assertEquals("/b/a%5Bb%5D.txt", GcsSignedUrlCanonicalRequest.path("/b/a[b].txt"));
        assertEquals("/b/a%21b%2Ac%27d%28e%29f.txt", GcsSignedUrlCanonicalRequest.path("/b/a!b*c'd(e)f.txt"));
    }

    @Test
    void unescapesLettersAndTildesInPaths() {
        assertEquals("/b/aAb.txt", GcsSignedUrlCanonicalRequest.path("/b/a%41b.txt"));
        assertEquals("/b/a~b.txt", GcsSignedUrlCanonicalRequest.path("/b/a%7Eb.txt"));
    }

    @Test
    void upperCasesEscapesInPaths() {
        assertEquals("/b/a%2Bb.txt", GcsSignedUrlCanonicalRequest.path("/b/a%2bb.txt"));
    }

    @Test
    void keepsSlashesAndEscapedSlashesApartInPaths() {
        assertEquals("/b/dir/sub/x.txt", GcsSignedUrlCanonicalRequest.path("/b/dir/sub/x.txt"));
        assertEquals("/b/dir//x.txt", GcsSignedUrlCanonicalRequest.path("/b/dir//x.txt"));
        assertEquals("/b/dir%2Fsub%2Fx.txt", GcsSignedUrlCanonicalRequest.path("/b/dir%2Fsub%2Fx.txt"));
    }

    @Test
    void keepsAMalformedEscapeInPathsAsTyped() {
        assertEquals("/b/a%zzb.txt", GcsSignedUrlCanonicalRequest.path("/b/a%zzb.txt"));
    }

    @Test
    void leavesCanonicalPathsUnchanged() {
        assertEquals("/b/a~b.txt", GcsSignedUrlCanonicalRequest.path("/b/a~b.txt"));
        assertEquals("/b/a%20b.txt", GcsSignedUrlCanonicalRequest.path("/b/a%20b.txt"));
        assertEquals("/b/a%25b.txt", GcsSignedUrlCanonicalRequest.path("/b/a%25b.txt"));
        assertEquals("/b/%E3%81%82.txt", GcsSignedUrlCanonicalRequest.path("/b/%E3%81%82.txt"));
    }

    @Test
    void readsAPlusAsASpaceInQueries() {
        assertEquals("prefix=a%20b", GcsSignedUrlCanonicalRequest.query("prefix=a+b"));
    }

    @Test
    void escapesSlashesInQueries() {
        assertEquals("prefix=a%2Fb", GcsSignedUrlCanonicalRequest.query("prefix=a/b"));
    }

    @Test
    void unescapesLettersAndTildesInQueries() {
        assertEquals("abc=1", GcsSignedUrlCanonicalRequest.query("%61bc=1"));
        assertEquals("prefix=~x", GcsSignedUrlCanonicalRequest.query("prefix=%7Ex"));
    }

    @Test
    void upperCasesEscapesInQueries() {
        assertEquals("prefix=a%2A", GcsSignedUrlCanonicalRequest.query("prefix=a%2a"));
        assertEquals("prefix=%E3%81%82", GcsSignedUrlCanonicalRequest.query("prefix=%e3%81%82"));
    }

    @Test
    void leavesACanonicalQueryUnchanged() {
        assertEquals("prefix=a%20b", GcsSignedUrlCanonicalRequest.query("prefix=a%20b"));
    }

    @Test
    void sortsQueryParametersByNameThenValue() {
        assertEquals("a=0&a=1&b=2", GcsSignedUrlCanonicalRequest.query("b=2&a=1&a=0"));
        assertEquals("Z=1&a=1", GcsSignedUrlCanonicalRequest.query("Z=1&a=1"));
    }

    @Test
    void givesAQueryParameterWithoutAValueAnEmptyOne() {
        assertEquals("flag=", GcsSignedUrlCanonicalRequest.query("flag"));
    }

    @Test
    void leavesTheSignatureOutOfTheQuery() {
        assertEquals("a=1", GcsSignedUrlCanonicalRequest.query("a=1&X-Goog-Signature=00"));
    }

    @Test
    void normalizesHeaderValuesLikeLiveGcs() {
        assertEquals("one two", GcsSignedUrlCanonicalRequest.headerValue(List.of("  one   two  ")));
        assertEquals("one,two", GcsSignedUrlCanonicalRequest.headerValue(List.of("one", "two")));
    }

    @ParameterizedTest
    @CsvSource({
            "storage.googleapis.com, 443, https, storage.googleapis.com",
            "storage.googleapis.com, 8080, https, storage.googleapis.com:8080",
            "storage.googleapis.com, 80, https, storage.googleapis.com:80",
            "localhost, 80, http, localhost",
            "localhost, 4588, http, localhost:4588",
    })
    void dropsOnlyTheSchemeDefaultPortLikeLiveGcs(String host, int port, String scheme, String canonical) {
        assertEquals(canonical, GcsSignedUrlCanonicalRequest.host(host, port, scheme));
    }

    @Test
    void lowerCasesAHost() {
        assertEquals("storage.googleapis.com",
                GcsSignedUrlCanonicalRequest.host("STORAGE.googleapis.com", -1, "https"));
    }
}
