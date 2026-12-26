package com.ourgiant.docscrubber.parser;

import com.ourgiant.docscrubber.model.Channel;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.model.ExtractionModel;
import com.ourgiant.docscrubber.model.SourceLocation;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;
import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Reads email files (.eml): the subject and address headers, every text body (plain and HTML — an
 * email often carries both, and a tool may read the one a person never sees), and each attachment
 * in a format DocScrubber reads, which is scanned by its own parser with its findings placed under
 * the attachment's name. An attached email is read the same way, up to {@link #MAX_DEPTH} deep.
 *
 * <p>Each part is written to a private temporary folder, parsed, and deleted. Attachments in other
 * formats (images, archives) are listed in a limitation rather than skipped silently. Other headers
 * (routing, signatures, X- headers) are written by mail software and are not scanned.</p>
 */
public final class EmlParser implements DocumentParser {

    static final int MAX_DEPTH = 3;
    private static final int MAX_PARTS = 500;
    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);

    /** Parses one extracted part; the registry, so attachments go to whichever parser reads them. */
    public interface PartParser {
        boolean isSupported(Path path);

        ExtractionModel parse(Path path) throws IOException;
    }

    private final PartParser parts;

    public EmlParser(PartParser parts) {
        this.parts = parts;
    }

    @Override
    public boolean supports(Path path) {
        return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".eml");
    }

    @Override
    public ExtractionModel parse(Path path) throws IOException {
        int depth = DEPTH.get();
        if (depth >= MAX_DEPTH) {
            throw new IOException("Emails are attached inside each other more than " + MAX_DEPTH + " deep.");
        }
        DEPTH.set(depth + 1);
        Path work = Files.createTempDirectory("docscrubber-eml");
        try (InputStream in = Files.newInputStream(path)) {
            Properties props = new Properties();
            props.setProperty("mail.mime.address.strict", "false");
            MimeMessage message = new MimeMessage(Session.getInstance(props), in);
            Walk walk = new Walk(work);
            headers(message, walk.fragments);
            walk.part(message, "Message", 0);
            if (!walk.unsupported.isEmpty()) {
                walk.limitations.add(walk.unsupported.size() + " attachment(s) in formats DocScrubber doesn't read were not scanned: "
                    + String.join(", ", walk.unsupported) + ".");
            }
            return new ExtractionModel(path, DocumentFormat.EML, walk.fragments, walk.limitations, walk.embedded);
        } catch (MessagingException e) {
            throw new IOException("Not a readable email: " + e.getMessage(), e);
        } finally {
            DEPTH.set(depth);
            deleteAll(work);
        }
    }

    private static void headers(MimeMessage message, List<TextFragment> out) throws MessagingException {
        String subject = message.getSubject();
        if (subject != null && !subject.isBlank()) {
            out.add(new TextFragment(subject.strip(), Channel.BODY, SourceLocation.field("Subject"), VisibilityAttributes.builder().build()));
        }
        for (String header : List.of("From", "Sender", "Reply-To", "To", "Cc")) {
            String[] values = message.getHeader(header);
            if (values == null) {
                continue;
            }
            for (String raw : values) {
                String text = addresses(raw);
                if (!text.isBlank()) {
                    // Headers, not metadata: a long To: line is ordinary and shouldn't trip the metadata length rule.
                    out.add(new TextFragment(text, Channel.HEADER_FOOTER, SourceLocation.field(header), VisibilityAttributes.builder().build()));
                }
            }
        }
    }

    /** Display names and addresses, decoded from =?utf-8?...?= words; the raw header if it doesn't parse. */
    private static String addresses(String raw) {
        try {
            List<String> out = new ArrayList<>();
            for (Address a : InternetAddress.parseHeader(raw, false)) {
                out.add(a instanceof InternetAddress ia ? ia.toUnicodeString() : a.toString());
            }
            return String.join(", ", out);
        } catch (MessagingException | RuntimeException e) {
            try {
                return MimeUtility.decodeText(raw).strip();
            } catch (IOException ex) {
                return raw.strip();
            }
        }
    }

    private static void deleteAll(Path dir) {
        try (Stream<Path> files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // a temp file left behind is removed by the system's temp cleanup
                }
            });
        } catch (IOException ignored) {
            // as above
        }
    }

    private final class Walk {
        final Path work;
        final List<TextFragment> fragments = new ArrayList<>();
        final List<String> limitations = new ArrayList<>();
        final List<String> unsupported = new ArrayList<>();
        int embedded;
        int count;
        final java.util.Map<String, Integer> bodies = new java.util.HashMap<>();

        Walk(Path work) {
            this.work = work;
        }

        void part(Part part, String label, int nesting) throws MessagingException, IOException {
            if (++count > MAX_PARTS) {
                throw new IOException("This email has more than " + MAX_PARTS + " parts, too many to scan in full.");
            }
            if (nesting > 30) {
                throw new IOException("This email's parts are nested too deeply to read.");
            }
            Object content;
            String type = part.getContentType() == null ? "text/plain" : part.getContentType().toLowerCase(Locale.ROOT);
            String filename = filename(part);
            boolean attachment = Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition()) || filename != null;

            if (part.isMimeType("multipart/*")) {
                content = part.getContent();
                if (content instanceof Multipart multi) {
                    for (int i = 0; i < multi.getCount(); i++) {
                        part(multi.getBodyPart(i), label, nesting + 1);
                    }
                }
                return;
            }
            if (part.isMimeType("message/rfc822")) {
                scan(part, "Attached email" + (filename == null ? "" : " " + filename), ".eml");
                return;
            }
            if (!attachment && part.isMimeType("text/plain")) {
                scan(part, body("text"), ".txt");
                return;
            }
            if (!attachment && part.isMimeType("text/html")) {
                scan(part, body("HTML"), ".html");
                return;
            }
            String name = filename != null ? filename : "unnamed " + type.replaceAll(";.*", "").strip();
            String extension = extension(filename, type);
            if (extension != null && parts.isSupported(Path.of("x" + extension))) {
                scan(part, "Attachment " + name, extension);
            } else {
                unsupported.add(name);
            }
        }

        /** "Message body (HTML)", then "Message body (HTML) 2" for a second one of the same kind. */
        private String body(String kind) {
            int n = bodies.merge(kind, 1, Integer::sum);
            return "Message body (" + kind + ")" + (n == 1 ? "" : " " + n);
        }

        /** Writes the part to the work folder, parses it, and files its fragments under {@code label}. */
        private void scan(Part part, String label, String extension) throws MessagingException, IOException {
            Path file = work.resolve("part-" + count + extension);
            if (part.isMimeType("text/*") && !part.isMimeType("text/rtf")) {
                // Decoded with the part's own charset, then stored as UTF-8 so the parser reads it right.
                Object content = part.getContent();
                Files.writeString(file, content instanceof String s ? s : new String(((InputStream) content).readAllBytes(), StandardCharsets.UTF_8));
            } else {
                try (InputStream in = part.getInputStream()) {
                    Files.copy(in, file);
                }
            }
            ExtractionModel model;
            try {
                model = parts.parse(file);
            } catch (IOException | RuntimeException e) {
                limitations.add(label + " could not be read, so it was not scanned: " + firstLine(e.getMessage()));
                return;
            } finally {
                Files.deleteIfExists(file);
            }
            for (TextFragment f : model.getFragments()) {
                fragments.add(new TextFragment(f.getText(), f.getChannel(), SourceLocation.field(label + ", " + f.getLocation().describe()),
                    f.getVisibility(), f.getBlock(), f.getSeparatorBefore()));
            }
            for (String l : model.getLimitations()) {
                limitations.add(label + ": " + l);
            }
            embedded += model.getEmbeddedObjectCount();
        }

        private static String firstLine(String message) {
            if (message == null) {
                return "unknown error";
            }
            int nl = message.indexOf('\n');
            return nl < 0 ? message : message.substring(0, nl);
        }

        private static String filename(Part part) {
            try {
                String name = part.getFileName();
                return name == null || name.isBlank() ? null : MimeUtility.decodeText(name).strip();
            } catch (MessagingException | IOException | RuntimeException e) {
                return null;
            }
        }

        /** The attachment's extension (".pdf"), from its name or else its type; null if neither says. */
        private static String extension(String filename, String type) {
            if (filename != null) {
                String base = filename.replaceAll(".*[/\\\\]", "");
                int dot = base.lastIndexOf('.');
                if (dot >= 0 && dot < base.length() - 1) {
                    String ext = base.substring(dot).toLowerCase(Locale.ROOT);
                    return ext.matches("\\.[a-z0-9]{1,8}") ? ext : null;
                }
            }
            String t = type.replaceAll(";.*", "").strip();
            Predicate<String> is = t::equals;
            if (is.test("application/pdf")) {
                return ".pdf";
            }
            if (is.test("text/plain")) {
                return ".txt";
            }
            if (is.test("text/html")) {
                return ".html";
            }
            if (is.test("application/json")) {
                return ".json";
            }
            if (t.endsWith("wordprocessingml.document")) {
                return ".docx";
            }
            if (t.endsWith("presentationml.presentation")) {
                return ".pptx";
            }
            if (t.endsWith("spreadsheetml.sheet")) {
                return ".xlsx";
            }
            return null;
        }
    }
}
