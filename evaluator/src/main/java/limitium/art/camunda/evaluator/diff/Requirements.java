package limitium.art.camunda.evaluator.diff;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Connections follow names: a table that checks a value another decision in the domain gives uses
 * that decision. After a merge the decision requirements are brought in line with the merged tables —
 * but only as far as that can be known for certain:
 *
 * <ul>
 *   <li>A table whose condition is exactly a name another decision gives requires that decision
 *       (the first decision giving a name is the one used). Missing requirements are added.</li>
 *   <li>A requirement is removed only when its decision no longer exists, or when the requiring
 *       table no longer mentions anything that decision gives — in any condition, cell or result.
 *       A table checking {@code upstream.score}, or using a value only inside its cells, keeps it.</li>
 *   <li>A decision that is not a table (a literal expression, say) keeps its requirements as they
 *       are, apart from ones pointing at a decision that is gone.</li>
 * </ul>
 *
 * Requirements that stay are left untouched, ids included, so the diagram's edges stay attached.
 */
public final class Requirements {

    /** A string literal, whose content is never a reference. */
    private static final Pattern STRING_LITERAL = Pattern.compile("\"(?:[^\"\\\\]|\\\\.)*\"");

    private Requirements() {
    }

    public static String sync(String xml) {
        Document doc = DmnMerger.dom(xml);
        sync(doc);
        return DmnMerger.serialize(doc);
    }

    static void sync(Document doc) {
        List<Element> decisions = DmnMerger.descendants(doc.getDocumentElement(), "decision");
        Map<String, Element> byId = new LinkedHashMap<String, Element>();
        Map<String, String> giver = new LinkedHashMap<String, String>();
        for (Element decision : decisions) {
            String id = decision.getAttribute("id");
            byId.put(id, decision);
            for (String name : gives(decision)) {
                if (!giver.containsKey(name)) {
                    giver.put(name, id);
                }
            }
        }
        for (Element decision : decisions) {
            String id = decision.getAttribute("id");
            boolean tabular = !DmnMerger.descendants(decision, "decisionTable").isEmpty();
            Set<String> needed = new LinkedHashSet<String>();
            if (tabular) {
                for (String name : checks(decision)) {
                    String from = giver.get(name);
                    if (from != null && !from.equals(id)) {
                        needed.add(from);
                    }
                }
            }
            String feel = tabular ? references(decision) : null;

            Element anchor = null;
            Set<String> present = new LinkedHashSet<String>();
            for (Element requirement : DmnMerger.children(decision, "informationRequirement")) {
                String target = requiredDecision(requirement);
                if (target == null) {
                    anchor = requirement; // a requirement on input data, which names do not decide
                    continue;
                }
                boolean gone = !byId.containsKey(target);
                boolean unused = !gone && tabular && !needed.contains(target) && !mentionsAny(feel, gives(byId.get(target)));
                if (gone || unused) {
                    DmnMerger.detach(requirement);
                } else {
                    present.add(target);
                    anchor = requirement;
                }
            }

            String ns = decision.getNamespaceURI();
            String prefix = decision.getPrefix() == null || decision.getPrefix().isEmpty() ? "" : decision.getPrefix() + ":";
            for (String from : needed) {
                if (present.contains(from)) {
                    continue;
                }
                Element requirement = doc.createElementNS(ns, prefix + "informationRequirement");
                requirement.setAttribute("id", "InformationRequirement_" + id + "_" + from);
                Element required = doc.createElementNS(ns, prefix + "requiredDecision");
                required.setAttribute("href", "#" + from);
                requirement.appendChild(required);
                if (anchor != null) {
                    DmnMerger.arrange(decision, Collections.singletonList(anchor), list(anchor, requirement), null);
                } else {
                    List<Element> none = Collections.emptyList();
                    DmnMerger.arrange(decision, none, Collections.singletonList(requirement), firstRequirementPlace(decision));
                }
                anchor = requirement;
            }
        }
    }

    private static List<Element> list(Element a, Element b) {
        List<Element> both = new ArrayList<Element>();
        both.add(a);
        both.add(b);
        return both;
    }

    /** The id a requirement points at, or null when it requires input data rather than a decision. */
    private static String requiredDecision(Element requirement) {
        List<Element> required = DmnMerger.descendants(requirement, "requiredDecision");
        if (required.isEmpty()) {
            return null;
        }
        String href = required.get(0).getAttribute("href").trim();
        return href.startsWith("#") ? href.substring(1) : href;
    }

    /** Requirements come after description/question/allowedAnswers/variable and before the logic. */
    private static Node firstRequirementPlace(Element decision) {
        NodeList children = decision.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n instanceof Element) {
                String local = n.getLocalName();
                if (!"description".equals(local) && !"extensionElements".equals(local) && !"question".equals(local)
                        && !"allowedAnswers".equals(local) && !"variable".equals(local)) {
                    return n;
                }
            }
        }
        return null;
    }

    private static List<String> gives(Element decision) {
        List<String> names = new ArrayList<String>();
        List<Element> tables = DmnMerger.descendants(decision, "decisionTable");
        if (!tables.isEmpty()) {
            for (Element output : DmnMerger.descendants(tables.get(0), "output")) {
                if (!output.getAttribute("name").isEmpty()) {
                    names.add(output.getAttribute("name"));
                }
            }
        } else {
            for (Element variable : DmnMerger.children(decision, "variable")) {
                if (!variable.getAttribute("name").isEmpty()) {
                    names.add(variable.getAttribute("name"));
                }
            }
        }
        return names;
    }

    /** What a table's conditions check, each taken whole: only an exact name is a certain connection. */
    private static List<String> checks(Element decision) {
        List<String> names = new ArrayList<String>();
        for (Element expression : DmnMerger.descendants(decision, "inputExpression")) {
            for (Element text : DmnMerger.descendants(expression, "text")) {
                names.add(text.getTextContent().trim());
            }
        }
        return names;
    }

    /** All the FEEL a decision holds — conditions, cells, results — with string literals blanked out. */
    private static String references(Element decision) {
        StringBuilder sb = new StringBuilder();
        for (Element text : DmnMerger.descendants(decision, "text")) {
            sb.append(STRING_LITERAL.matcher(text.getTextContent()).replaceAll("\"\"")).append('\n');
        }
        return sb.toString();
    }

    /** Whether any of the names appears in the text as a whole word (so {@code upstream.score} mentions upstream). */
    private static boolean mentionsAny(String feel, List<String> names) {
        for (String name : names) {
            if (Pattern.compile("(?<![\\p{L}\\p{N}_])" + Pattern.quote(name) + "(?![\\p{L}\\p{N}_])").matcher(feel).find()) {
                return true;
            }
        }
        return false;
    }
}
