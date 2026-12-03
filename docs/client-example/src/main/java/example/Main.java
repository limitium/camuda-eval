package example;

import limitium.art.camunda.evaluator.Evaluation;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Follows one application's topic and, each time what runs changes, prices a trade with the demo's
 * fee rules. Arguments: brokers, topic, tier (default: the demo's dev brokers and emea-street).
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        String brokers = args.length > 0 ? args[0] : "localhost:19092";
        String topic = args.length > 1 ? args[1] : "dmn-emea-street-dev";
        String tier = args.length > 2 ? args[2] : "dev";

        Properties kafka = new Properties();
        kafka.put("bootstrap.servers", brokers);
        try (RuleFeed feed = new RuleFeed(kafka, topic, tier, Collections.singleton("fee")).start()) {
            String shown = null;
            while (true) {
                String status = feed.status();
                if (!status.equals(shown)) {
                    shown = status;
                    System.out.println("status: " + status);
                    if (feed.ready()) {
                        price(feed.rules());
                    }
                }
                Thread.sleep(200);
            }
        }
    }

    private static void price(RuleFeed.RuleSet rules) {
        Map<String, Object> trade = new HashMap<>();
        trade.put("country", "US");
        trade.put("market", "NYSE");
        trade.put("amount", 2000000);
        trade.put("qty", 100);
        Evaluation code = rules.evaluate("fee", "FeeCode", trade);
        Evaluation fee = rules.evaluate("fee", "FeeCalculator", trade);
        System.out.println("  US/NYSE 2,000,000 x100 with " + rules + ": FeeCode " + code.result().getSingleResult().getEntryMap()
                + ", FeeCalculator " + fee.result().getSingleResult().getEntryMap());
    }
}
