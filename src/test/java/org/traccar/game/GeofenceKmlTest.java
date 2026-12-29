/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.Test;
import org.traccar.geofence.GeofencePolygon;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class GeofenceKmlTest {

    private static final String SQUARE = "8.5,47.1 8.6,47.1 8.6,47.2 8.5,47.1";
    private static final String SQUARE_WKT = "POLYGON ((47.1 8.5, 47.1 8.6, 47.2 8.6, 47.1 8.5))";

    private static String polygon(String coordinates) {
        return "<Polygon><outerBoundaryIs><LinearRing><coordinates>" + coordinates
                + "</coordinates></LinearRing></outerBoundaryIs></Polygon>";
    }

    private static String placemark(String name, String content) {
        return "<Placemark>" + (name != null ? "<name>" + name + "</name>" : "") + content + "</Placemark>";
    }

    private static String kml(String content) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><kml xmlns=\"http://www.opengis.net/kml/2.2\"><Document>"
                + "<name>Document</name>" + content + "</Document></kml>";
    }

    private static GeofenceKml.Polygon named(String name, String area) {
        return new GeofenceKml.Polygon(name, area);
    }

    private static String refusal(String kml) {
        return assertThrows(BadRequestException.class, () -> GeofenceKml.read(kml, "file")).getMessage();
    }

    @Test
    void readsEveryPolygonInDocumentOrderAndIgnoresPointsAndLines() throws Exception {
        String other = "9,46,400\n\t9.1,46,400\r\n9.1,46.1,400";
        var result = GeofenceKml.read(kml(
                placemark("Spot", "<Point><coordinates>1,2</coordinates></Point>")
                        + "<Folder>" + placemark("Zone 1", polygon(SQUARE)) + "</Folder>"
                        + placemark("Path", "<LineString><coordinates>1,2 3,4</coordinates></LineString>")
                        + placemark("Zone 2", "<MultiGeometry>" + polygon(SQUARE) + "<MultiGeometry>"
                                + polygon(other) + "</MultiGeometry></MultiGeometry>")), "file");
        String closed = "POLYGON ((46 9, 46 9.1, 46.1 9.1, 46 9))";
        assertEquals(List.of(named("Zone 1", SQUARE_WKT), named("Zone 2", SQUARE_WKT), named("Zone 2", closed)),
                result);
        assertTrue(new GeofencePolygon(result.get(2).area()).containsPoint(46.03, 9.07));
    }

    @Test
    void readsFilesWithPrefixesAndWithoutNamespace() {
        String prefixed = "<k:kml xmlns:k=\"http://www.opengis.net/kml/2.2\"><k:Placemark><k:name>A</k:name>"
                + "<k:Polygon><k:outerBoundaryIs><k:LinearRing><k:coordinates>" + SQUARE
                + "</k:coordinates></k:LinearRing></k:outerBoundaryIs></k:Polygon></k:Placemark></k:kml>";
        assertEquals(List.of(named("A", SQUARE_WKT)), GeofenceKml.read(prefixed, "file"));
        // An undeclared prefix and no namespace at all.
        assertEquals(List.of(named("B", SQUARE_WKT)),
                GeofenceKml.read("<kml>" + placemark("B", "<gx:extra/>" + polygon(SQUARE)) + "</kml>", "file"));
    }

    @Test
    void namesComeFromThePlacemarkElseTheFile() {
        String unnamed = kml(placemark(null, polygon(SQUARE)));
        assertEquals("My file", GeofenceKml.read(unnamed, " My file ").getFirst().name());
        assertEquals("Geofence", GeofenceKml.read(unnamed, null).getFirst().name());
        assertEquals("Geofence", GeofenceKml.read(unnamed, " ").getFirst().name());
        assertEquals("file", GeofenceKml.read(kml(polygon(SQUARE)), "file").getFirst().name());
        assertEquals("Zone 1", GeofenceKml.read(
                kml(placemark(" Zone\n 1\t", polygon(SQUARE))), "file").getFirst().name());
        assertEquals("x".repeat(128), GeofenceKml.read(
                kml(placemark("x".repeat(200), polygon(SQUARE))), "file").getFirst().name());
    }

    @Test
    void aFileNameOfMacOsEqualsTheSameNameTyped() {
        String kml = "<kml><Polygon><outerBoundaryIs><LinearRing><coordinates>8,47 9,47 9,48 8,47"
                + "</coordinates></LinearRing></outerBoundaryIs></Polygon></kml>";

        assertEquals("Z\u00fcrich", GeofenceKml.read(kml, "Zu\u0308rich").getFirst().name());
    }

    @Test
    void readsTheEncodingThatTheFileDeclares() {
        String latin = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><kml>"
                + placemark("Zürich", polygon(SQUARE)) + "</kml>";
        assertEquals("Zürich",
                GeofenceKml.read(latin.getBytes(StandardCharsets.ISO_8859_1), "file").getFirst().name());
        byte[] marked = ("\uFEFF" + kml(placemark("Zürich", polygon(SQUARE)))).getBytes(StandardCharsets.UTF_8);
        assertEquals("Zürich", GeofenceKml.read(marked, "file").getFirst().name());
        assertEquals("Zürich", GeofenceKml.read(
                new String(marked, StandardCharsets.UTF_8), "file").getFirst().name());
    }

    @Test
    void refusesWhatCannotBecomeAGeofence() {
        assertEquals("The file contains no polygon.",
                refusal(kml(placemark("Spot", "<Point><coordinates>1,2</coordinates></Point>"))));
        String hole = "<Polygon><outerBoundaryIs><LinearRing><coordinates>" + SQUARE
                + "</coordinates></LinearRing></outerBoundaryIs><innerBoundaryIs><LinearRing><coordinates>" + SQUARE
                + "</coordinates></LinearRing></innerBoundaryIs></Polygon>";
        assertEquals("Polygon 2 (Ring) has a hole, which a geofence cannot have.",
                refusal(kml(placemark("Fine", polygon(SQUARE)) + placemark("Ring", hole))));
        for (String few : new String[] {"", "8,47 8.1,47", "8,47 8.1,47 8,47", "8,47 8.0,47.0 8.1,47 8,47"}) {
            assertEquals("Polygon 1 (Few) has fewer than 3 different points.",
                    refusal(kml(placemark("Few", polygon(few)))), few);
        }
        for (String bad : new String[] {"8", "x,47", "8,NaN", "Infinity,47", "181,47", "8,-90.5", "8,1e-999999999",
                "8,47,1,2"}) {
            assertEquals("Polygon 1 (Bad) has a coordinate that is not a valid position: " + bad,
                    refusal(kml(placemark("Bad", polygon(SQUARE + " " + bad)))));
        }
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            huge.append("8.1234567,47.").append(1000 + i).append(' ');
        }
        assertEquals("Polygon 1 (Huge) has too many points to be stored; simplify its outline.",
                refusal(kml(placemark("Huge", polygon(huge.toString())))));
        assertTrue(refusal("<kml><Placemark>").startsWith("The file is not readable KML"));
        assertTrue(refusal("").startsWith("The file is not readable KML"));
    }

    @Test
    void refusesADocumentTypeDeclaration() {
        String attack = "<?xml version=\"1.0\"?><!DOCTYPE kml [<!ENTITY secret SYSTEM \"file:///etc/passwd\">]><kml>"
                + placemark("&secret;", polygon(SQUARE)) + "</kml>";
        assertTrue(refusal(attack).contains("DOCTYPE"));
    }

    @Test
    void whatIsWrittenReadsBackWithTheSameNamesAndDigits() {
        List<GeofenceKml.Polygon> geofences = List.of(
                named("Zürich <\"Süd\"> & 'Nord' / 2",
                        "POLYGON ((47.123456789012345 8.50, 47.2 -8.6, -47.2 8.6, 47.123456789012345 8.50))"),
                named("Zone 2", SQUARE_WKT));
        String written = GeofenceKml.write(geofences);
        assertTrue(written.contains("8.50,47.123456789012345 -8.6,47.2"));
        assertEquals(geofences, GeofenceKml.read(written, "file"));

        // Exponents are written out, and an open ring is closed.
        String open = GeofenceKml.write(List.of(named("Open", "POLYGON((1E-7 1, 2 1, 2 2))")));
        assertTrue(open.contains("<coordinates>1,0.0000001 1,2 2,2 1,0.0000001</coordinates>"), open);

        assertThrows(BadRequestException.class,
                () -> GeofenceKml.write(List.of(named("Round", "CIRCLE (47 8, 100)"))));
    }

    @Test
    void onlySimplePolygonsAreSimple() {
        assertTrue(GeofenceKml.simple(SQUARE_WKT));
        assertTrue(GeofenceKml.simple("POLYGON((47 8, 48 8, 48 9))"));
        for (String area : new String[] {null, "", "POLYGON", "POLYGON ((47 8, 48 8, 47 8))",
                "POLYGON ((47 8, 48 8, 48 9), (47 8, 48 8, 48 9))", "POLYGON ((47 8, 48 8, 48 x))",
                "POLYGON ((47 8, 48 8, 91 9))", "POLYGON ((47 8, 48 8, 48 9,))", "POLYGON ((47  8, 48 8, 48 9))",
                "CIRCLE (47 8, 100)", "LINESTRING (47 8, 48 8, 48 9)",
                "MULTIPOLYGON (((47 8, 48 8, 48 9)))"}) {
            assertFalse(GeofenceKml.simple(area), area);
        }
    }

    @Test
    void freeNamesAreNumberedWithinTheColumn() {
        Set<String> taken = new HashSet<>(Set.of("zone 2"));
        assertEquals("Zone 2 (2)", GeofenceKml.freeName("Zone 2", taken));
        assertEquals("Zone 2 (3)", GeofenceKml.freeName("Zone 2", taken));
        assertEquals("Zone 3", GeofenceKml.freeName("Zone 3", taken));
        String full = "x".repeat(128);
        assertEquals(full, GeofenceKml.freeName(full, taken));
        assertEquals("x".repeat(124) + " (2)", GeofenceKml.freeName(full, taken));
    }

}
