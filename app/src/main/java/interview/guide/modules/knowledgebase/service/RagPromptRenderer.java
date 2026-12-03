package interview.guide.modules.knowledgebase.service;

import interview.guide.common.ai.PromptSecurityConstants;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.core.io.ResourceLoader;

final class RagPromptRenderer {
  private final PromptTemplate system;
  private final PromptTemplate user;
  private final PromptTemplate rewrite;
  private final PromptTemplate agentSystem;
  private final PromptTemplate agentUser;
  private final String citationInstruction;

  RagPromptRenderer(KnowledgeBaseQueryProperties properties, ResourceLoader resources) throws IOException {
    citationInstruction = resources.getResource("classpath:prompts/knowledgebase-evidence-citations.st")
        .getContentAsString(StandardCharsets.UTF_8);
    system = load(resources, properties.getSystemPromptPath());
    user = load(resources, properties.getUserPromptPath());
    rewrite = load(resources, properties.getRewritePromptPath());
    agentSystem = load(resources, properties.getTools().getAgentSystemPromptPath());
    agentUser = load(resources, properties.getTools().getAgentUserPromptPath());
  }

  private PromptTemplate load(ResourceLoader resources, String path) throws IOException {
    return new PromptTemplate(resources.getResource(path).getContentAsString(StandardCharsets.UTF_8));
  }

  String citationInstruction(boolean enabled) {
    return enabled ? "\n" + citationInstruction : "";
  }

  String system() {
    return system.render() + PromptSecurityConstants.ANTI_INJECTION_INSTRUCTION;
  }

  String fallbackSystem() {
    return system.render(Map.of());
  }

  String user(String context, String question) {
    return user.render(variables("context", context, "question", question));
  }

  String agentSystem() {
    return agentSystem.render(Map.of());
  }

  String agentUser(String context, String question) {
    return agentUser.render(variables("context", context, "question", question));
  }

  String rewrite(String question, String history) {
    return rewrite.render(variables("question", question, "history", history));
  }

  private Map<String, Object> variables(String firstKey, String firstValue, String secondKey, String secondValue) {
    Map<String, Object> values = new HashMap<>();
    values.put(firstKey, firstValue);
    values.put(secondKey, secondValue);
    return values;
  }
}
