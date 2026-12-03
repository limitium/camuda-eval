package limitium.art.camunda.evaluator;

import org.camunda.bpm.dmn.engine.impl.DefaultDmnEngineConfiguration;
import org.camunda.bpm.dmn.engine.impl.spi.el.DmnScriptEngineResolver;
import org.camunda.bpm.dmn.engine.impl.spi.el.ElExpression;
import org.camunda.bpm.dmn.engine.impl.spi.el.ElProvider;
import org.camunda.bpm.model.dmn.DmnModelInstance;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

import javax.script.ScriptEngine;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;

/**
 * Only FEEL runs.
 *
 * <p>Camunda's engine evaluates whatever expression language a DMN file names: JUEL, and any JSR-223
 * script engine on the classpath (JavaScript, Groovy…). Both reach arbitrary Java, so a file anyone can
 * edit or upload would run code on the server. FEEL cannot: external FEEL functions, its one way out
 * to Java, are disabled in the engine's FEEL configuration.
 *
 * <p>So a file naming any other language is refused before it is parsed, with a message saying where,
 * and the engine itself is built with JUEL and scripting switched off, so nothing else can run even if
 * the check were bypassed.
 */
public final class DmnSafety {

    private static final String EXPRESSION_LANGUAGE = "expressionLanguage";

    private DmnSafety() {
    }

    /** Raised for a file that names an expression language other than FEEL. */
    public static class NonFeelExpressionException extends RuntimeException {
        public NonFeelExpressionException(String message) {
            super(message);
        }
    }

    /**
     * Refuses a file whose default or any element's expression language is not FEEL.
     *
     * @throws NonFeelExpressionException naming the first element that uses another language
     * @throws IllegalArgumentException   when the text is not well-formed XML
     */
    public static void requireFeelOnly(String dmnXml) {
        Document document;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            document = factory.newDocumentBuilder().parse(new InputSource(new StringReader(dmnXml)));
        } catch (Exception e) {
            throw new IllegalArgumentException("the DMN is not well-formed XML: " + e.getMessage(), e);
        }
        requireFeelOnly(document.getDocumentElement());
    }

    /** The same check on a model already read, so evaluating a file parses it only once. */
    public static void requireFeelOnly(DmnModelInstance model) {
        Node root = model.getDocument().getDomSource().getNode();
        requireFeelOnly(root instanceof Document ? ((Document) root).getDocumentElement() : (Element) root);
    }

    /**
     * Whether Camunda evaluates this expression language as FEEL: the DMN 1.1, 1.2 and 1.3 FEEL
     * namespaces, or "feel" in any case. These are exactly the values the engine itself accepts, so a
     * file passing here is one the engine runs as FEEL throughout.
     */
    public static boolean isFeel(String expressionLanguage) {
        return DefaultDmnEngineConfiguration.FEEL_EXPRESSION_LANGUAGE.equals(expressionLanguage)
                || DefaultDmnEngineConfiguration.FEEL_EXPRESSION_LANGUAGE_DMN12.equals(expressionLanguage)
                || DefaultDmnEngineConfiguration.FEEL_EXPRESSION_LANGUAGE_DMN13.equals(expressionLanguage)
                || DefaultDmnEngineConfiguration.FEEL_EXPRESSION_LANGUAGE_ALTERNATIVE.equalsIgnoreCase(expressionLanguage);
    }

    /**
     * Builds the engine to run FEEL and nothing else: every default language is FEEL, JUEL and script
     * engines refuse to start. Defence in depth behind {@link #requireFeelOnly}.
     */
    static DefaultDmnEngineConfiguration feelOnly(DefaultDmnEngineConfiguration configuration) {
        configuration.setEnableFeelLegacyBehavior(false);
        configuration.setDefaultInputExpressionExpressionLanguage(DefaultDmnEngineConfiguration.FEEL_EXPRESSION_LANGUAGE);
        configuration.setDefaultInputEntryExpressionLanguage(DefaultDmnEngineConfiguration.FEEL_EXPRESSION_LANGUAGE);
        configuration.setDefaultOutputEntryExpressionLanguage(DefaultDmnEngineConfiguration.FEEL_EXPRESSION_LANGUAGE);
        configuration.setDefaultLiteralExpressionLanguage(DefaultDmnEngineConfiguration.FEEL_EXPRESSION_LANGUAGE);
        configuration.setElProvider(new ElProvider() {
            @Override
            public ElExpression createExpression(String expression) {
                throw new NonFeelExpressionException("JUEL expressions are disabled; only FEEL is evaluated");
            }
        });
        configuration.setScriptEngineResolver(new DmnScriptEngineResolver() {
            @Override
            public ScriptEngine getScriptEngineForLanguage(String language) {
                // The engine refuses an expression whose language has no script engine.
                return null;
            }
        });
        return configuration;
    }

    /**
     * Walks every element rather than the ones known to carry the attribute (definitions, input
     * expressions, input and output entries, literal expressions), so an element a later DMN version
     * gives it is covered too. A prefixed attribute of the same name is refused as well: nothing
     * legitimate needs one, and it is simpler than knowing which spellings the engine reads.
     */
    private static void requireFeelOnly(Element root) {
        Node node = root;
        while (node != null) {
            if (node instanceof Element) {
                check((Element) node);
            }
            node = next(node, root);
        }
    }

    private static void check(Element element) {
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Attr attribute = (Attr) attributes.item(i);
            String name = attribute.getLocalName() != null ? attribute.getLocalName() : attribute.getName();
            if (EXPRESSION_LANGUAGE.equals(name) && !isFeel(attribute.getValue())) {
                String kind = element.getLocalName() != null ? element.getLocalName() : element.getTagName();
                String id = element.getAttribute("id");
                throw new NonFeelExpressionException("only FEEL expressions are allowed, but " + kind
                        + (id.isEmpty() ? "" : " '" + id + "'") + " uses expression language '" + attribute.getValue()
                        + "'; remove the expressionLanguage attribute or write the expression in FEEL");
            }
        }
    }

    /** Depth-first document order without recursion, so a deeply nested file cannot overflow the stack. */
    private static Node next(Node node, Node root) {
        if (node.getFirstChild() != null) {
            return node.getFirstChild();
        }
        while (node != null && node != root) {
            if (node.getNextSibling() != null) {
                return node.getNextSibling();
            }
            node = node.getParentNode();
        }
        return null;
    }
}
