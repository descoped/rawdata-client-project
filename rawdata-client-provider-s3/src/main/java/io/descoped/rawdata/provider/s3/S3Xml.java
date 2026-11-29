package io.descoped.rawdata.provider.s3;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The XML S3 and STS answer with, read with the JDK's parser: an error's code and message, a page of a listing, and
 * the credentials STS gives. A document type is refused, so no entity is ever expanded or fetched.
 */
final class S3Xml {

    private static final String REQUEST_ID = "RequestId";

    private S3Xml() {
    }

    /**
     * An error S3 or STS answered.
     *
     * @param code      the error's code, such as {@code NoSuchKey}, or empty if the answer had none
     * @param message   its message, or empty
     * @param requestId the request's id, or empty
     */
    record Error(String code, String message, String requestId) {
    }

    /**
     * A page of {@code ListObjectsV2}.
     *
     * @param keys      the keys, decoded
     * @param nextToken the token of the next page, or null if this is the last
     */
    record ListPage(List<String> keys, String nextToken) {
    }

    /**
     * Credentials STS gave.
     *
     * @param accessKeyId     the access key id
     * @param secretAccessKey the secret access key
     * @param sessionToken    the session token
     * @param expiration      when they expire, as STS wrote it (ISO 8601)
     */
    record StsCredentials(String accessKeyId, String secretAccessKey, String sessionToken, String expiration) {
        @Override
        public String toString() {
            return "StsCredentials{accessKeyId=" + accessKeyId + ", expiration=" + expiration + '}';
        }
    }

    /**
     * The error in an answer's body; an empty or unreadable body gives an error without a code.
     *
     * @param body the body
     * @return the error
     */
    static Error error(byte[] body) {
        if (body.length == 0) {
            return new Error("", "", "");
        }
        try {
            Element root = parse(body).getDocumentElement();
            // S3 answers <Error>; STS answers <ErrorResponse><Error>...</Error><RequestId>
            Element error = "Error".equals(root.getLocalName()) ? root : first(root, "Error").orElse(root);
            String requestId = text(error, REQUEST_ID);
            return new Error(text(error, "Code"), text(error, "Message"), requestId.isEmpty() ? text(root, REQUEST_ID) : requestId);
        } catch (IOException e) {
            return new Error("", new String(body, StandardCharsets.UTF_8), "");
        }
    }

    /**
     * A page of a listing made with {@code encoding-type=url}.
     *
     * @param body the answer's body
     * @return the page
     * @throws IOException if the body is not a listing
     */
    static ListPage listPage(byte[] body) throws IOException {
        Element root = parse(body).getDocumentElement();
        if (!"ListBucketResult".equals(root.getLocalName())) {
            throw new IOException("Not a listing: <" + root.getLocalName() + ">");
        }
        List<String> keys = new ArrayList<>();
        NodeList contents = root.getElementsByTagNameNS("*", "Contents");
        for (int i = 0; i < contents.getLength(); i++) {
            keys.add(URLDecoder.decode(text((Element) contents.item(i), "Key"), StandardCharsets.UTF_8));
        }
        boolean truncated = "true".equals(text(root, "IsTruncated"));
        String next = text(root, "NextContinuationToken");
        if (truncated && next.isEmpty()) {
            throw new IOException("A truncated listing without a continuation token");
        }
        return new ListPage(List.copyOf(keys), truncated ? next : null);
    }

    /**
     * The credentials in an answer of {@code AssumeRole} or {@code AssumeRoleWithWebIdentity}.
     *
     * @param body the answer's body
     * @return the credentials
     * @throws IOException if the body holds none
     */
    static StsCredentials stsCredentials(byte[] body) throws IOException {
        Element root = parse(body).getDocumentElement();
        NodeList found = root.getElementsByTagNameNS("*", "Credentials");
        if (found.getLength() == 0) {
            throw new IOException("STS answered without credentials: <" + root.getLocalName() + ">");
        }
        Element credentials = (Element) found.item(0);
        StsCredentials read = new StsCredentials(text(credentials, "AccessKeyId"), text(credentials, "SecretAccessKey"),
                text(credentials, "SessionToken"), text(credentials, "Expiration"));
        if (read.accessKeyId().isEmpty() || read.secretAccessKey().isEmpty() || read.sessionToken().isEmpty()
                || read.expiration().isEmpty()) {
            throw new IOException("STS answered with incomplete credentials");
        }
        return read;
    }

    private static Document parse(byte[] body) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler()); // fails on a fatal error, prints nothing
            return builder.parse(new ByteArrayInputStream(body));
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Unreadable XML: " + e.getMessage(), e);
        }
    }

    private static Optional<Element> first(Element parent, String name) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && name.equals(element.getLocalName())) {
                return Optional.of(element);
            }
        }
        return Optional.empty();
    }

    /**
     * The text of a direct child, or empty.
     */
    private static String text(Element parent, String name) {
        return first(parent, name).map(element -> element.getTextContent().strip()).orElse("");
    }
}
