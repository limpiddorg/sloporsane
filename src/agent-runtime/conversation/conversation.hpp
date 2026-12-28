#ifndef SOS_CONVERSATION_HPP
#define SOS_CONVERSATION_HPP

#include <memory>
#include <vector>

#include "messages/message.hpp"
#include "messages/flow_result.hpp"
#include "provider_format.hpp"
#include "transformers/message_provider_transformer.hpp"

class Conversation {
 public:
  explicit Conversation(ProviderFormat provider);

  void append(const Message& message);
  void append(const nlohmann::json& providerResponse);
  std::optional<FlowResult> appendFlowResponse(const nlohmann::json& providerResponse);
  // Display metadata does not participate in the cached provider input.
   void setLastGenerationMetadata(GenerationMetadata metadata);
    void setLastElapsedMs(std::uint64_t elapsedMs);
    void setLastModelCall(ModelCallMetadata metadata);
   // Rebuild only the wire context; keep the original messages for history/replay UI.
   void rebuildProviderContext(std::size_t portableBefore);
  // A single replaceable provider item, never a journal message or compaction input.
  void setMemoryCatalog(const std::string& text);

  ProviderFormat getProvider() const;
  const std::vector<Message>& getMessages() const;
  const nlohmann::json& getProviderFormat() const;
  std::size_t portableMessageCount() const { return portableCount; }

 private:
  ProviderFormat provider;
  std::vector<Message> messages;
  std::size_t portableCount = 0;
  nlohmann::json providerFormat = nlohmann::json::array();
  std::string memoryCatalog;
  std::size_t memoryIndex = 0;
  std::unique_ptr<MessageProviderTransformer> messageTransformer;
};

#endif  // SOS_CONVERSATION_HPP
