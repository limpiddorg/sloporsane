#include "credentials.hpp"
#include <openssl/pem.h>
#include <openssl/rand.h>
#include <openssl/x509v3.h>
#include <sys/stat.h>

namespace sos::web {
namespace {
template<class T, void (*Free)(T*)> using Owned = std::unique_ptr<T, decltype(Free)>;
using Key = Owned<EVP_PKEY, EVP_PKEY_free>;
using Cert = Owned<X509, X509_free>;
void check(bool result) { if (!result) throw std::runtime_error("Cannot provision private web TLS credentials"); }
Key key() {
    Owned<EVP_PKEY_CTX, EVP_PKEY_CTX_free> context(EVP_PKEY_CTX_new_id(EVP_PKEY_EC, nullptr), EVP_PKEY_CTX_free);
    check(context && EVP_PKEY_keygen_init(context.get()) > 0);
    check(EVP_PKEY_CTX_set_ec_paramgen_curve_nid(context.get(), NID_X9_62_prime256v1) > 0);
    EVP_PKEY* result = nullptr;
    check(EVP_PKEY_keygen(context.get(), &result) > 0);
    return Key(result, EVP_PKEY_free);
}
void extension(X509* cert, X509* issuer, int nid, const char* text) {
    X509V3_CTX context{};
    X509V3_set_ctx(&context, issuer, cert, nullptr, nullptr, 0);
    Owned<X509_EXTENSION, X509_EXTENSION_free> value(
        X509V3_EXT_conf_nid(nullptr, &context, nid, text), X509_EXTENSION_free);
    check(value && X509_add_ext(cert, value.get(), -1) == 1);
}
Cert certificate(EVP_PKEY* publicKey, const char* name, long serial, X509* issuer, EVP_PKEY* signer) {
    Cert result(X509_new(), X509_free);
    check(result && X509_set_version(result.get(), 2) == 1);
    check(ASN1_INTEGER_set(X509_get_serialNumber(result.get()), serial) == 1);
    check(X509_gmtime_adj(X509_getm_notBefore(result.get()), -60) != nullptr);
    // Credentials are per launch, never renewed silently or persisted as provider credentials.
    check(X509_gmtime_adj(X509_getm_notAfter(result.get()), 7 * 24 * 3600) != nullptr);
    check(X509_set_pubkey(result.get(), publicKey) == 1);
    auto* subject = X509_get_subject_name(result.get());
    check(X509_NAME_add_entry_by_txt(subject, "CN", MBSTRING_ASC,
        reinterpret_cast<const unsigned char*>(name), -1, -1, 0) == 1);
    check(X509_set_issuer_name(result.get(), issuer ? X509_get_subject_name(issuer) : subject) == 1);
    extension(result.get(), issuer ? issuer : result.get(), NID_basic_constraints,
        issuer ? "critical,CA:FALSE" : "critical,CA:TRUE,pathlen:0");
    extension(result.get(), issuer ? issuer : result.get(), NID_key_usage,
        issuer ? "critical,digitalSignature" : "critical,keyCertSign,cRLSign");
    if (issuer) {
        extension(result.get(), issuer, NID_ext_key_usage, serial == 2 ? "serverAuth" : "clientAuth");
        if (serial == 2) extension(result.get(), issuer, NID_subject_alt_name, "DNS:sos-web-relay");
    }
    check(X509_sign(result.get(), signer, EVP_sha256()) > 0);
    return result;
}
void save(const std::filesystem::path& directory, const char* name, X509* cert, EVP_PKEY* privateKey = nullptr) {
    const auto path = directory / name;
    std::unique_ptr<BIO, decltype(&BIO_free)> file(BIO_new_file(path.c_str(), "wx"), BIO_free);
    check(bool(file));
    check(chmod(path.c_str(), 0600) == 0);
    check(privateKey ? PEM_write_bio_PrivateKey(file.get(), privateKey, nullptr, nullptr, 0, nullptr, nullptr) == 1
                     : PEM_write_bio_X509(file.get(), cert) == 1);
}
}
void createCredentials(const std::filesystem::path& directory) {
    for (const auto* name : {"host", "client"}) {
        const auto path = directory / name;
        if (!std::filesystem::create_directories(path)) throw std::runtime_error("TLS directory must be new");
        std::filesystem::permissions(path, std::filesystem::perms::owner_all);
    }
    auto caKey = key();
    auto ca = certificate(caKey.get(), "SOS web launch", 1, nullptr, caKey.get());
    for (bool server : {true, false}) {
        const auto path = directory / (server ? "host" : "client");
        auto leafKey = key();
        auto leaf = certificate(leafKey.get(), server ? "sos-web-relay" : "sos-web-client",
            server ? 2 : 3, ca.get(), caKey.get());
        save(path, "ca.pem", ca.get());
        save(path, "cert.pem", leaf.get());
        save(path, "key.pem", nullptr, leafKey.get());
    }
    // The signing key is not written, mounted or retained after provisioning.
}
void configureTls(ssl::context& context, const std::filesystem::path& directory, bool server) {
    if (SSL_CTX_set_min_proto_version(context.native_handle(), TLS1_3_VERSION) != 1)
        throw std::runtime_error("TLS 1.3 is required");
    context.set_options(ssl::context::no_compression);
    context.load_verify_file((directory / "ca.pem").string());
    context.use_certificate_chain_file((directory / "cert.pem").string());
    context.use_private_key_file((directory / "key.pem").string(), ssl::context::pem);
    context.set_verify_mode(ssl::verify_peer | (server ? ssl::verify_fail_if_no_peer_cert : 0));
    if (!server) context.set_verify_callback(ssl::host_name_verification("sos-web-relay"));
}
}
