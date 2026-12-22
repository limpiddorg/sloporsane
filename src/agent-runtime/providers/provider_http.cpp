#include "provider_http.hpp"
#include "generation_retry.hpp"
#include "responses_stream_assembler.hpp"
#include "../common/sse_decoder.hpp"
#include <cpr/cpr.h>
#include <strings.h>

std::string formatProviderTimeout(std::chrono::milliseconds duration) {
    auto value = duration.count();
    std::string unit = "millisecond";
    if (value >= 60000 && value % 60000 == 0) {
        value /= 60000;
        unit = "minute";
    } else if (value >= 1000 && value % 1000 == 0) {
        value /= 1000;
        unit = "second";
    }
    return std::to_string(value) + " " + unit + (value == 1 ? "" : "s");
}

void ProviderRequestTimeouts::validate() const {
    if (total.count() <= 0 || idle.count() <= 0)
        throw std::invalid_argument("Provider request timeouts must be positive");
}

static std::string postBody(const std::string& url, const std::string& bearer, const cpr::Header& headers,
    const nlohmann::json& request, core::CancellationCheck cancelled, const std::string& provider,
    ProviderRequestTimeouts timeouts, SseDecoder* decoder) {
    timeouts.validate();
    core::checkCancellation(cancelled);
    constexpr auto CONNECT_TIMEOUT = std::chrono::seconds(15);
    constexpr std::size_t MAX_RESPONSE_BYTES = 64 * 1024 * 1024;
    std::string output;
    auto lastReceived = std::chrono::steady_clock::now();
    const bool requestedStream = request.value("stream", false);
    bool monitorIdle = requestedStream;
    bool idleTimeout = false;
    bool oversized = false;
    std::size_t received = 0;
    bool success = false, sse = false, started = false;
    std::exception_ptr decodeError;
    const auto post = [&](auto... credentials) {
        return cpr::Post(cpr::Url{url}, credentials..., headers, cpr::Body{request.dump()},
        cpr::ConnectTimeout{CONNECT_TIMEOUT}, cpr::Timeout{timeouts.total}, cpr::Redirect{false},
        cpr::HeaderCallback{[&](std::string_view header, intptr_t) {
            if (!decoder || received) return true;
            if (header.starts_with("HTTP/")) {
                const auto space = header.find(' ');
                success = space != header.npos && header.substr(space).starts_with(" 2");
                sse = requestedStream;
            } else if (header.size() >= 13 && strncasecmp(header.data(), "content-type:", 13) == 0) {
                const auto value = header.find_first_not_of(" \t", 13);
                if (value != header.npos && header.find_first_of("; \t\r\n", value) - value == 17 &&
                    strncasecmp(header.data() + value, "text/event-stream", 17) == 0) sse = true;
            }
            return true;
        }},
        cpr::ProgressCallback{[&](auto, auto, auto, auto, intptr_t) {
            if (cancelled && cancelled()) return false;
            idleTimeout = monitorIdle && std::chrono::steady_clock::now() - lastReceived >= timeouts.idle;
            return !idleTimeout;
        }},
        cpr::WriteCallback{[&](std::string_view bytes, intptr_t) {
            if (!bytes.empty()) {
                lastReceived = std::chrono::steady_clock::now();
                monitorIdle = true;
            }
            if (bytes.size() > MAX_RESPONSE_BYTES - received) { oversized = true; return false; }
            // A JSON error (including a quota error) is not an event stream, even on HTTP 200.
            received += bytes.size();
            if (!started && sse) {
                const auto first = bytes.find_first_not_of(" \t\r\n");
                if (first == bytes.npos) return true;
                started = true;
                if (bytes[first] == '{') sse = false;
            }
            try {
                if (decoder && success && sse) decoder->feed(bytes);
                else output.append(bytes);
            } catch (...) {
                decodeError = std::current_exception();
                return false;
            }
            return true;
        }});
    };
    const auto response = bearer.empty() ? post() : post(cpr::Bearer{bearer});
    core::checkCancellation(cancelled);
    if (decodeError) std::rethrow_exception(decodeError);
    if (oversized) throw std::runtime_error(provider + " response exceeds the size limit");
    if (idleTimeout)
        throw RetryableGenerationError(provider + " inactivity timeout: no response data received for " +
            formatProviderTimeout(timeouts.idle));
    if (response.error.code == cpr::ErrorCode::OPERATION_TIMEDOUT)
        throw RetryableGenerationError(provider + " request timeout (total limit: " + formatProviderTimeout(timeouts.total) +
            "; connection limit: " + formatProviderTimeout(CONNECT_TIMEOUT) + ")");
    // Never expose raw diagnostics, headers or bodies that may contain private data.
    if (retryableTransportError(response.error.code))
        throw RetryableGenerationError(provider + " connection interrupted");
    if (response.error.code != cpr::ErrorCode::OK)
        throw std::runtime_error(provider + " transport error (" + std::to_string(response.error.code) + ")");
    const auto body = nlohmann::json::parse(output, nullptr, false);
    if (body.is_object() && body.contains("error") && !body.at("error").is_null() &&
        !retryableApiError(body.at("error")))
        throw std::runtime_error(provider + " " + describeApiError(body.at("error")));
    if (retryableHttpStatus(response.status_code))
        throw RetryableGenerationError(provider + " HTTP error " + std::to_string(response.status_code), true);
    if (response.status_code < 200 || response.status_code >= 300) {
        const auto detail = body.is_object() && body.contains("error")
            ? ": " + describeApiError(body.at("error")) : "";
        throw std::runtime_error(provider + " HTTP error " + std::to_string(response.status_code) + detail);
    }
    return output;
}

std::string postProviderResponse(const std::string& url, const std::string& bearer, const cpr::Header& headers,
    const nlohmann::json& request, core::CancellationCheck cancelled, const std::string& provider,
    ProviderRequestTimeouts timeouts) {
    return postBody(url, bearer, headers, request, std::move(cancelled), provider, timeouts, nullptr);
}

nlohmann::json postResponses(const std::string& url, const std::string& bearer, const cpr::Header& headers,
    const nlohmann::json& request, core::CancellationCheck cancelled, const std::string& provider,
    ProviderRequestTimeouts timeouts, const OutputTextHandler& preview) {
    ResponsesStreamAssembler assembler(preview);
    bool streamed = false;
    SseDecoder decoder([&](std::string_view data) {
        streamed = true;
        assembler.consumeData(data);
    });
    const auto body = postBody(url, bearer, headers, request, std::move(cancelled), provider, timeouts, &decoder);
    decoder.finish();
    auto response = streamed || (body.empty() && request.value("stream", false))
        ? assembler.finish() : nlohmann::json::parse(body, nullptr, false);
    checkGenerationResponse(response, provider);
    return response;
}

nlohmann::json getProviderJson(const std::string& url, const ProviderAuthorization& auth,
    core::CancellationCheck cancelled, const std::string& operation) {
    core::checkCancellation(cancelled);
    cpr::Header headers{{"Accept", "application/json"}, {"User-Agent", "sos"}};
    if (auth.codex) {
        headers["originator"] = "sos";
        if (!auth.accountId.empty()) headers["ChatGPT-Account-Id"] = auth.accountId;
    }
    std::string output;
    const auto request = [&](auto... credentials) {
        return cpr::Get(cpr::Url{url}, credentials..., headers,
            cpr::ConnectTimeout{5000}, cpr::Timeout{15000}, cpr::Redirect{false},
            cpr::ProgressCallback{[cancelled](auto, auto, auto, auto, intptr_t) { return !cancelled || !cancelled(); }},
            cpr::WriteCallback{[&output](std::string_view bytes, intptr_t) {
                if (output.size() + bytes.size() > 16 * 1024 * 1024) return false;
                output.append(bytes);
                return true;
            }});
    };
    const auto response = auth.bearer.empty() ? request() : request(cpr::Bearer{auth.bearer});
    core::checkCancellation(cancelled);
    if (retryableTransportError(response.error.code))
        throw RetryableGenerationError(operation + " failed: network error or timeout");
    if (response.error.code != cpr::ErrorCode::OK) throw std::runtime_error(operation + " failed: transport error");
    const auto result = nlohmann::json::parse(output, nullptr, false);
    if (result.is_object() && result.contains("error") && quotaApiError(result.at("error")))
        throw std::runtime_error(operation + " " + describeApiError(result.at("error")));
    if (retryableHttpStatus(response.status_code))
        throw RetryableGenerationError(operation + " HTTP error " + std::to_string(response.status_code), true);
    if (response.status_code < 200 || response.status_code >= 300)
        throw std::runtime_error(operation + " HTTP error " + std::to_string(response.status_code));
    if (!result.is_object()) throw std::runtime_error(operation + " returned invalid JSON");
    return result;
}
