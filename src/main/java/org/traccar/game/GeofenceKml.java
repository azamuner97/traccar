/*
 * Copyright 2026 Traccar Tool contributors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package org.traccar.game;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Geofences as KML files. A stored area is WKT with latitude first, {@code POLYGON ((lat lon, ...))}; KML lists
 * longitude first. Numbers keep their digits both ways, so an exported file uploaded again gives the same points.
 */
public final class GeofenceKml {

    public static final String MEDIA_TYPE = "application/vnd.google-earth.kml+xml";

    /** The lengths of the name and area columns of {@code tc_geofences}. */
    static final int NAME_LENGTH = 128;
    static final int AREA_LENGTH = 4096;

    /** Beyond any real coordinate; keeps an exponent from being written out as megabytes of zeros. */
    private static final int MAX_SCALE = 100;

    private static final Pattern WKT = Pattern.compile("POLYGON ?\\(\\(([^()]*)\\)\\)\\s*");

    /** A named polygon with its area as WKT. */
    public record Polygon(String name, String area) {
    }

    private record Point(String latitude, String longitude) {
        private boolean samePlace(Point other) {
            return new BigDecimal(latitude).compareTo(new BigDecimal(other.latitude)) == 0
                    && new BigDecimal(longitude).compareTo(new BigDecimal(other.longitude)) == 0;
        }
    }

    private GeofenceKml() {
    }

    /** Every polygon of the file in document order; points and lines are ignored. */
    public static List<Polygon> read(String kml, String fallbackName) {
        String text = kml.startsWith("\uFEFF") ? kml.substring(1) : kml;
        return read(new InputSource(new StringReader(text)), fallbackName);
    }

    /** {@link #read(String, String)} for a file as uploaded, in the encoding that it declares itself. */
    public static List<Polygon> read(byte[] kml, String fallbackName) {
        return read(new InputSource(new ByteArrayInputStream(kml)), fallbackName);
    }

    private static List<Polygon> read(InputSource source, String fallbackName) {
        NodeList elements;
        try {
            elements = parser().parse(source).getElementsByTagName("*");
        } catch (SAXException | IOException error) {
            throw GameErrors.invalid("The file is not readable KML: " + error.getMessage());
        }
        List<Polygon> polygons = new ArrayList<>();
        for (int i = 0; i < elements.getLength(); i++) {
            Element element = (Element) elements.item(i);
            if (localName(element).equals("Polygon")) {
                String name = name(element, fallbackName);
                String label = "Polygon " + (polygons.size() + 1) + " (" + name + ")";
                polygons.add(new Polygon(name, area(element, label)));
            }
        }
        if (polygons.isEmpty()) {
            throw GameErrors.invalid("The file contains no polygon.");
        }
        return polygons;
    }

    private static DocumentBuilder parser() {
        try {
            // Without namespace awareness an undeclared prefix is no error.
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            // The default handler prints errors to the console.
            builder.setErrorHandler(new DefaultHandler());
            return builder;
        } catch (ParserConfigurationException error) {
            throw new IllegalStateException(error);
        }
    }

    private static String localName(Node node) {
        String name = node.getNodeName();
        return name.substring(name.indexOf(':') + 1);
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> result = new ArrayList<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && localName(element).equals(name)) {
                result.add(element);
            }
        }
        return result;
    }

    private static List<Element> descendants(Element parent, String name) {
        List<Element> result = new ArrayList<>();
        NodeList elements = parent.getElementsByTagName("*");
        for (int i = 0; i < elements.getLength(); i++) {
            if (localName(elements.item(i)).equals(name)) {
                result.add((Element) elements.item(i));
            }
        }
        return result;
    }

    private static String name(Element polygon, String fallbackName) {
        String name = "";
        for (Node node = polygon.getParentNode(); node instanceof Element element; node = node.getParentNode()) {
            if (localName(element).equals("Placemark")) {
                List<Element> names = children(element, "name");
                if (!names.isEmpty()) {
                    name = clean(names.getFirst().getTextContent());
                }
                break;
            }
        }
        if (name.isEmpty() && fallbackName != null) {
            name = clean(fallbackName);
        }
        return name.isEmpty() ? "Geofence" : name;
    }

    /**
     * A name as it is stored: no control characters, trimmed, and short enough for its column. File names of macOS
     * have letters and their accents apart; composed, they equal the same name typed.
     */
    private static String clean(String name) {
        StringBuilder result = new StringBuilder();
        Normalizer.normalize(name, Normalizer.Form.NFC).codePoints()
                .filter(c -> !Character.isISOControl(c) && c != 0xFFFE && c != 0xFFFF
                        && (c < Character.MIN_SURROGATE || c > Character.MAX_SURROGATE))
                .forEach(result::appendCodePoint);
        return cut(result.toString().strip(), NAME_LENGTH);
    }

    private static String cut(String text, int length) {
        if (text.length() <= length) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
        return text.substring(0, end).strip();
    }

    private static String area(Element polygon, String label) {
        if (!descendants(polygon, "innerBoundaryIs").isEmpty()) {
            throw GameErrors.invalid(label + " has a hole, which a geofence cannot have.");
        }
        List<Element> outer = descendants(polygon, "outerBoundaryIs");
        List<Element> rings = descendants(outer.isEmpty() ? polygon : outer.getFirst(), "coordinates");
        if (outer.size() > 1 || rings.size() > 1) {
            throw GameErrors.invalid(label + " has more than one outline.");
        }
        List<Point> points = new ArrayList<>();
        String coordinates = rings.isEmpty() ? "" : rings.getFirst().getTextContent().strip();
        for (String tuple : coordinates.isEmpty() ? new String[0] : coordinates.split("\\s+")) {
            String[] values = tuple.split(",", -1);
            Point point = values.length == 2 || values.length == 3 ? point(values[1], values[0]) : null;
            if (point == null) {
                throw GameErrors.invalid(label + " has a coordinate that is not a valid position: " + tuple);
            }
            points.add(point);
        }
        if (distinct(points) < 3) {
            throw GameErrors.invalid(label + " has fewer than 3 different points.");
        }
        String area = wkt(points);
        if (area.length() > AREA_LENGTH) {
            throw GameErrors.invalid(label + " has too many points to be stored; simplify its outline.");
        }
        return area;
    }

    /** The point with its numbers written without exponent, or null when they are no position. */
    private static Point point(String latitude, String longitude) {
        String lat = number(latitude, 90);
        String lon = number(longitude, 180);
        return lat != null && lon != null ? new Point(lat, lon) : null;
    }

    private static String number(String value, int limit) {
        try {
            BigDecimal number = new BigDecimal(value);
            if (Math.abs(number.scale()) > MAX_SCALE || number.abs().compareTo(BigDecimal.valueOf(limit)) > 0) {
                return null;
            }
            return number.toPlainString();
        } catch (NumberFormatException error) {
            return null;
        }
    }

    private static int distinct(List<Point> points) {
        Set<List<BigDecimal>> places = new HashSet<>();
        for (Point point : points) {
            places.add(List.of(new BigDecimal(point.latitude).stripTrailingZeros(),
                    new BigDecimal(point.longitude).stripTrailingZeros()));
        }
        return places.size();
    }

    /** The closed ring as stored. */
    private static String wkt(List<Point> points) {
        List<String> ring = new ArrayList<>();
        for (Point point : closed(points)) {
            ring.add(point.latitude + " " + point.longitude);
        }
        return "POLYGON ((" + String.join(", ", ring) + "))";
    }

    private static List<Point> closed(List<Point> points) {
        List<Point> ring = new ArrayList<>(points);
        if (!ring.getFirst().samePlace(ring.getLast())) {
            ring.add(ring.getFirst());
        }
        return ring;
    }

    /** The points of a stored polygon with one ring and at least 3 different ones, or null. */
    private static List<Point> points(String area) {
        var matcher = area != null ? WKT.matcher(area) : null;
        if (matcher == null || !matcher.matches()) {
            return null;
        }
        List<Point> points = new ArrayList<>();
        for (String pair : matcher.group(1).split(",", -1)) {
            String[] values = pair.strip().split("\\s");
            Point point = values.length == 2 ? point(values[0], values[1]) : null;
            if (point == null) {
                return null;
            }
            points.add(point);
        }
        return distinct(points) < 3 ? null : points;
    }

    /** Whether the area is a polygon that monitoring can evaluate and a KML file can hold. */
    public static boolean simple(String area) {
        return points(area) != null;
    }

    /** A KML document with one placemark per geofence. */
    public static String write(List<Polygon> geofences) {
        StringBuilder kml = new StringBuilder("""
                <?xml version="1.0" encoding="UTF-8"?>
                <kml xmlns="http://www.opengis.net/kml/2.2">
                  <Document>
                """);
        for (Polygon geofence : geofences) {
            List<Point> points = points(geofence.area());
            if (points == null) {
                throw GameErrors.invalid("\"" + geofence.name() + "\" is not a simple polygon and cannot be exported.");
            }
            List<String> ring = new ArrayList<>();
            for (Point point : closed(points)) {
                ring.add(point.longitude + "," + point.latitude);
            }
            String name = clean(geofence.name()).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            kml.append("    <Placemark>\n      <name>").append(name).append("</name>\n")
                    .append("      <Polygon><outerBoundaryIs><LinearRing><coordinates>")
                    .append(String.join(" ", ring))
                    .append("</coordinates></LinearRing></outerBoundaryIs></Polygon>\n    </Placemark>\n");
        }
        return kml.append("  </Document>\n</kml>\n").toString();
    }

    /**
     * The name, or the first of {@code name (2)}, {@code name (3)} ... that is free, and marks it as taken. Names
     * that differ only in case count as the same: {@code taken} holds them in lower case.
     */
    public static String freeName(String name, Set<String> taken) {
        String result = name;
        for (int number = 2; !taken.add(result.toLowerCase(Locale.ROOT)); number++) {
            String suffix = " (" + number + ")";
            result = cut(name, NAME_LENGTH - suffix.length()) + suffix;
        }
        return result;
    }

}
