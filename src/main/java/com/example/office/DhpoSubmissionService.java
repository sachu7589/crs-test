package com.example.office;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

@Service
public class DhpoSubmissionService {

    private static final Logger log = LoggerFactory.getLogger(DhpoSubmissionService.class);

    private static final String ENDPOINT = "https://dhpo.eclaimlink.ae/ValidateTransactions.asmx";
    private static final String SOAP_ACTION = "http://www.eClaimLink.ae/SearchTransactions";

    // Fixed values per spec
    private static final int TRANSACTION_ID = 2;
    private static final int MAX_RECORD_COUNT = 200;
    private static final int[] DIRECTIONS = { 1, 2 };
    private static final int[] TRANSACTION_STATUSES = { 1, 2, 3, 4 };

    // minRecordCount is used as a paging offset: page 0 -> -1, page 1 -> 0,
    // then step by MAX_RECORD_COUNT (200, 400, 600 ...).
    private static final int PAGE_STEP = MAX_RECORD_COUNT;
    private static final int MAX_CONSECUTIVE_EMPTY = 3;
    private static final int MAX_PAGES = 200; // safety cap per direction/status/range

    // Window chunking: split [from, to] into ~1 month slices that overlap so we
    // never drop records sitting on a boundary (dedup handles the repeats).
    private static final int CHUNK_MONTHS = 1;
    private static final int OVERLAP_DAYS = 1;

    // DHPO expects 'dd/MM/yyyy hh:mm:ss'. We accept a few common inputs and normalise.
    private static final DateTimeFormatter DHPO_FORMAT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");
    private static final DateTimeFormatter[] INPUT_FORMATS = {
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss"),
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
    };
    private static final DateTimeFormatter[] INPUT_DATE_FORMATS = {
            DateTimeFormatter.ofPattern("dd/MM/yyyy"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd"),
    };

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    private final OfficeRepository officeRepository;
    private final SubmissionTransactionRepository transactionRepository;

    public DhpoSubmissionService(OfficeRepository officeRepository,
            SubmissionTransactionRepository transactionRepository) {
        this.officeRepository = officeRepository;
        this.transactionRepository = transactionRepository;
    }

    /**
     * Iterates every office and fetches submission transactions for the given
     * window, persisting any new rows.
     */
    public FetchSummary fetchAll(String fromDate, String toDate) {
        List<DateRange> ranges = monthRanges(parseInput(fromDate), parseInput(toDate));
        FetchSummary summary = new FetchSummary();
        for (Office office : officeRepository.findAll()) {
            try {
                OfficeFetchStats stats = fetchForOffice(office, ranges);
                summary.add(office.getId(), stats, null);
            } catch (Exception e) {
                log.error("Fetch failed for office {} ({})", office.getId(), office.getOfficeName(), e);
                summary.add(office.getId(), new OfficeFetchStats(), e.getMessage());
            }
        }
        return summary;
    }

    private OfficeFetchStats fetchForOffice(Office office, List<DateRange> ranges) throws Exception {
        OfficeFetchStats stats = new OfficeFetchStats();
        for (DateRange range : ranges) {
            for (int direction : DIRECTIONS) {
                for (int status : TRANSACTION_STATUSES) {
                    paginate(office, direction, status, range, stats);
                }
            }
        }
        return stats;
    }

    /**
     * Walks minRecordCount pages (-1, 0, 200, 400 ...) for one office / direction /
     * status / date-window, persisting new rows, and stops after
     * {@link #MAX_CONSECUTIVE_EMPTY} empty pages in a row.
     */
    private void paginate(Office office, int direction, int status, DateRange range, OfficeFetchStats stats)
            throws Exception {
        int consecutiveEmpty = 0;
        for (int page = 0; page < MAX_PAGES && consecutiveEmpty < MAX_CONSECUTIVE_EMPTY; page++) {
            int minRecordCount = minRecordCountForPage(page);
            ParsedResponse parsed = fetchPage(office, direction, status, minRecordCount, range);
            stats.soapCalls++;
            stats.parsed += parsed.transactions().size();
            if (parsed.message() != null && !parsed.message().isBlank()) {
                stats.addMessage(range.from() + ".." + range.to()
                        + " dir=" + direction + " status=" + status
                        + " minRecordCount=" + minRecordCount + ": " + parsed.message());
            }

            if (parsed.transactions().isEmpty()) {
                consecutiveEmpty++;
                continue;
            }
            consecutiveEmpty = 0;
            for (SubmissionTransaction tx : parsed.transactions()) {
                if (tx.getFileId() == null || tx.getFileId().isBlank()) {
                    continue;
                }
                if (transactionRepository.existsByOfficeIdAndFileId(office.getId(), tx.getFileId())) {
                    stats.duplicates++;
                    continue;
                }
                transactionRepository.save(tx);
                stats.inserted++;
            }
        }
    }

    private int minRecordCountForPage(int page) {
        if (page == 0) {
            return -1;
        }
        return (page - 1) * PAGE_STEP; // page 1 -> 0, page 2 -> 200, page 3 -> 400 ...
    }

    private ParsedResponse fetchPage(Office office, int direction, int status, int minRecordCount, DateRange range)
            throws Exception {
        String requestXml = buildEnvelope(office.getUsername(), office.getPassword(), direction,
                status, minRecordCount, range.from(), range.to());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(ENDPOINT))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "text/xml; charset=utf-8")
                .header("SOAPAction", SOAP_ACTION)
                .POST(HttpRequest.BodyPublishers.ofString(requestXml, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("SOAP call failed with HTTP " + response.statusCode()
                    + ": " + response.body());
        }
        return parseResponse(response.body(), office.getId());
    }

    /** Splits the window into overlapping ~1-month slices in DHPO date format. */
    private List<DateRange> monthRanges(LocalDateTime from, LocalDateTime to) {
        List<DateRange> ranges = new ArrayList<>();
        if (from == null || to == null || !from.isBefore(to)) {
            ranges.add(new DateRange(format(from), format(to)));
            return ranges;
        }
        LocalDateTime cursor = from;
        while (cursor.isBefore(to)) {
            LocalDateTime chunkEnd = cursor.plusMonths(CHUNK_MONTHS);
            if (chunkEnd.isAfter(to)) {
                chunkEnd = to;
            }
            LocalDateTime overlapEnd = chunkEnd.plusDays(OVERLAP_DAYS);
            if (overlapEnd.isAfter(to)) {
                overlapEnd = to;
            }
            ranges.add(new DateRange(format(cursor), format(overlapEnd)));
            cursor = chunkEnd;
        }
        return ranges;
    }

    /** Parses common date inputs into a LocalDateTime; null if blank/unparseable. */
    private LocalDateTime parseInput(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        for (DateTimeFormatter fmt : INPUT_FORMATS) {
            try {
                return LocalDateTime.parse(value, fmt);
            } catch (Exception ignored) {
                // try next
            }
        }
        for (DateTimeFormatter fmt : INPUT_DATE_FORMATS) {
            try {
                return LocalDate.parse(value, fmt).atStartOfDay();
            } catch (Exception ignored) {
                // try next
            }
        }
        log.warn("Could not parse date '{}'; this window will be sent empty", raw);
        return null;
    }

    /** DHPO requires 'dd/MM/yyyy HH:mm:ss'; empty string when no bound is given. */
    private String format(LocalDateTime value) {
        return value == null ? "" : value.format(DHPO_FORMAT);
    }

    private String buildEnvelope(String login, String pwd, int direction, int transactionStatus,
            int minRecordCount, String fromDate, String toDate) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<soap:Envelope"
                + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
                + " xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\""
                + " xmlns:soap=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                + "<soap:Body>"
                + "<SearchTransactions xmlns=\"http://www.eClaimLink.ae/\">"
                + "<login>" + esc(login) + "</login>"
                + "<pwd>" + esc(pwd) + "</pwd>"
                + "<direction>" + direction + "</direction>"
                + "<callerLicense></callerLicense>"
                + "<ePartner></ePartner>"
                + "<transactionID>" + TRANSACTION_ID + "</transactionID>"
                + "<TransactionStatus>" + transactionStatus + "</TransactionStatus>"
                + "<transactionFileName></transactionFileName>"
                + "<transactionFromDate>" + esc(fromDate) + "</transactionFromDate>"
                + "<transactionToDate>" + esc(toDate) + "</transactionToDate>"
                + "<minRecordCount>" + minRecordCount + "</minRecordCount>"
                + "<maxRecordCount>" + MAX_RECORD_COUNT + "</maxRecordCount>"
                + "</SearchTransactions>"
                + "</soap:Body>"
                + "</soap:Envelope>";
    }

    /**
     * The SOAP body returns the matched transactions as an embedded XML string.
     * We parse the outer envelope, pull that inner XML, then map each transaction
     * node onto a {@link SubmissionTransaction}.
     */
    private ParsedResponse parseResponse(String soapBody, Long officeId) throws Exception {
        List<SubmissionTransaction> result = new ArrayList<>();
        Document outer = parseXml(soapBody);
        String resultCode = firstText(outer, "SearchTransactionsResult");
        String errorMessage = firstText(outer, "errorMessage");

        // The transactions payload is in an element (e.g. <foundTransactions>) whose
        // text content is itself escaped XML. Scan candidate elements for nested XML.
        String innerXml = extractInnerXml(outer);
        if (innerXml == null || innerXml.isBlank()) {
            StringBuilder message = new StringBuilder();
            message.append("SearchTransactionsResult=")
                    .append(resultCode == null || resultCode.isBlank() ? "?" : resultCode.trim())
                    .append(" (").append(describeResult(resultCode)).append(")");
            if (errorMessage != null && !errorMessage.isBlank()) {
                message.append(", errorMessage=").append(errorMessage.trim());
            }
            return new ParsedResponse(result, message.toString());
        }

        Document inner = parseXml(innerXml);
        // A transaction node is any element that carries a FileID either as an
        // attribute or as a direct child element. DHPO uses both shapes.
        NodeList all = inner.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            Node node = all.item(i);
            if (!(node instanceof Element el)) {
                continue;
            }
            String fileId = field(el, "FileID", "FileId", "fileID", "fileId");
            if (fileId == null || fileId.isBlank()) {
                continue;
            }
            SubmissionTransaction tx = new SubmissionTransaction();
            tx.setOfficeId(officeId);
            tx.setFileId(fileId.trim());
            tx.setFileName(field(el, "FileName", "fileName", "filename"));
            tx.setSenderId(field(el, "SenderID", "SenderId", "senderID"));
            tx.setReceiverId(field(el, "ReceiverID", "ReceiverId", "receiverID"));
            tx.setRecordCount(field(el, "RecordCount", "recordCount"));
            tx.setTransactionDate(field(el, "TransactionDate", "transactionDate", "TransactionDateTime", "Date"));
            tx.setDownload(parseBool(field(el, "IsDownloaded", "isDownloaded", "IsDownload", "Downloaded")));
            result.add(tx);
        }
        String message = result.isEmpty()
                ? "foundTransactions XML returned, but no FileID nodes were parsed"
                : null;
        return new ParsedResponse(result, message);
    }

    /**
     * Reads a field from an element, checking (1) its attributes and (2) its direct
     * child elements. Intentionally non-recursive so the wrapping root node does not
     * get mistaken for a transaction.
     */
    private String field(Element el, String... names) {
        for (String name : names) {
            String attr = el.getAttribute(name);
            if (attr != null && !attr.isBlank()) {
                return attr.trim();
            }
        }
        NodeList children = el.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (!(child instanceof Element childEl)) {
                continue;
            }
            String localName = childEl.getLocalName() != null ? childEl.getLocalName() : childEl.getNodeName();
            for (String name : names) {
                if (name.equalsIgnoreCase(localName)) {
                    String content = childEl.getTextContent();
                    if (content != null && !content.isBlank()) {
                        return content.trim();
                    }
                }
            }
        }
        return null;
    }

    private String describeResult(String code) {
        if (code == null || code.isBlank()) {
            return "unknown";
        }
        return switch (code.trim()) {
            case "-1" -> "login failed for the user";
            case "-2" -> "validation failed with errors";
            case "-3" -> "a required parameter is empty/null/invalid";
            case "-4" -> "unexpected error occurred";
            case "-5" -> "date range longer than 100 days";
            case "-6" -> "specified file not found";
            case "-7" -> "transaction not supported";
            case "-10" -> "no search criteria found";
            case "-999" -> "unexpected/server error (possibly account locked)";
            default -> code.startsWith("-") ? "error" : "transaction count";
        };
    }

    private String firstText(Document document, String tagName) {
        NodeList nodes = document.getElementsByTagNameNS("*", tagName);
        if (nodes.getLength() == 0) {
            nodes = document.getElementsByTagName(tagName);
        }
        if (nodes.getLength() == 0) {
            return null;
        }
        return nodes.item(0).getTextContent();
    }

    private String extractInnerXml(Document outer) {
        // Prefer the well-known element name, then fall back to any element whose
        // text content looks like XML.
        for (String tag : new String[] { "foundTransactions", "SearchTransactionsResult", "result" }) {
            NodeList nodes = outer.getElementsByTagNameNS("*", tag);
            for (int i = 0; i < nodes.getLength(); i++) {
                String content = nodes.item(i).getTextContent();
                if (content != null && content.contains("<")) {
                    return content;
                }
            }
        }
        // Last resort: any element whose content embeds markup.
        NodeList all = outer.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            String content = all.item(i).getTextContent();
            if (content != null && content.contains("<") && content.contains(">")
                    && content.toLowerCase().contains("fileid")) {
                return content;
            }
        }
        return null;
    }

    private Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private boolean parseBool(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim().toLowerCase();
        return v.equals("true") || v.equals("1") || v.equals("yes");
    }

    private static String esc(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    public static class FetchSummary {
        private int totalOffices;
        private int totalInserted;
        private int totalParsed;
        private int totalDuplicates;
        private int totalSoapCalls;
        private final List<OfficeResult> offices = new ArrayList<>();

        void add(Long officeId, OfficeFetchStats stats, String error) {
            totalOffices++;
            totalInserted += stats.inserted;
            totalParsed += stats.parsed;
            totalDuplicates += stats.duplicates;
            totalSoapCalls += stats.soapCalls;
            offices.add(new OfficeResult(officeId, stats.inserted, stats.parsed, stats.duplicates,
                    stats.soapCalls, stats.messages, error));
        }

        public int getTotalOffices() {
            return totalOffices;
        }

        public int getTotalInserted() {
            return totalInserted;
        }

        public int getTotalParsed() {
            return totalParsed;
        }

        public int getTotalDuplicates() {
            return totalDuplicates;
        }

        public int getTotalSoapCalls() {
            return totalSoapCalls;
        }

        public List<OfficeResult> getOffices() {
            return offices;
        }
    }

    private static class OfficeFetchStats {
        private int inserted;
        private int parsed;
        private int duplicates;
        private int soapCalls;
        private final List<String> messages = new ArrayList<>();

        private void addMessage(String message) {
            if (messages.size() < 5) {
                messages.add(message);
            }
        }
    }

    private record ParsedResponse(List<SubmissionTransaction> transactions, String message) {
    }

    private record DateRange(String from, String to) {
    }

    public record OfficeResult(Long officeId, int inserted, int parsed, int duplicates,
            int soapCalls, List<String> messages, String error) {
    }
}
