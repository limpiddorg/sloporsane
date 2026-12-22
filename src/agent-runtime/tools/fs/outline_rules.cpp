#include "outline_rules.hpp"

#include <algorithm>
#include <cctype>
#include <initializer_list>

namespace outline {
namespace {
using View = std::string_view;
using Types = std::initializer_list<View>;

bool oneOf(View value, Types types) { return std::ranges::find(types, value) != types.end(); }
bool valid(TSNode node) { return !ts_node_is_null(node); }
View type(TSNode node) { return valid(node) ? ts_node_type(node) : ""; }
TSNode field(TSNode node, View key) {
    return valid(node) ? ts_node_child_by_field_name(node, key.data(), key.size()) : TSNode{};
}
TSNode child(TSNode node, unsigned index = 0) {
    return valid(node) ? ts_node_named_child(node, index) : TSNode{};
}
TSNode find(TSNode node, Types types) {
    if (!valid(node)) return {};
    const auto count = std::min(ts_node_named_child_count(node), 64u);
    for (unsigned i = 0; i < count; ++i) {
        const auto candidate = child(node, i);
        if (oneOf(type(candidate), types)) return candidate;
    }
    return {};
}

std::string compact(View source, std::size_t limit = 240) {
    std::string out;
    bool space = false;
    for (const unsigned char ch : source) {
        if (std::isspace(ch)) { space = !out.empty(); continue; }
        if (out.size() >= limit && (ch & 0xc0) != 0x80) return out + "...";
        if (space) out += ' ';
        out += ch;
        space = false;
    }
    return out;
}

View unquote(View value) {
    if (value.size() >= 2 && (value.front() == '\'' || value.front() == '"' || value.front() == '`') &&
        value.front() == value.back()) return value.substr(1, value.size() - 2);
    return value;
}

std::size_t lastRow(TSNode node) {
    const auto end = ts_node_end_point(node);
    return std::max(ts_node_start_point(node).row + 1, end.row + (end.column != 0));
}

// Follow the callee, never its arguments, generic type arguments or receiver.
TSNode simpleName(TSNode node) {
    for (int i = 0; i < 16 && valid(node); ++i) {
        const auto t = type(node);
        if (oneOf(t, {"identifier", "field_identifier", "type_identifier", "property_identifier", "simple_identifier",
                      "name", "word", "constant", "destructor_name", "operator_name", "private_property_identifier"})) return node;
        if (oneOf(t, {"field_expression", "selector_expression"})) node = field(node, "field");
        else if (t == "attribute") node = field(node, "attribute");
        else if (t == "member_expression") node = field(node, "property");
        else if (oneOf(t, {"qualified_identifier", "scoped_identifier", "template_function", "template_method",
                           "template_type", "scoped_type_identifier", "qualified_name"})) node = field(node, "name");
        else if (oneOf(t, {"navigation_expression", "navigation_suffix", "dot_index_expression", "method_index_expression"}))
            node = child(node, ts_node_named_child_count(node) - 1);
        else if (oneOf(t, {"generic_function", "generic_type", "generic_name", "parenthesized_expression",
                           "command_name", "non_null_expression"})) node = child(node);
        else if (t == "member_access_expression") node = field(node, "name");
        else return {};
    }
    return {};
}

bool typeScope(View kind) {
    return oneOf(kind, {"class", "struct", "interface", "impl", "enum", "trait", "object", "record", "protocol", "extension"});
}
}

View Syntax::text(TSNode part) const {
    if (!valid(part)) return {};
    return source.substr(ts_node_start_byte(part), ts_node_end_byte(part) - ts_node_start_byte(part));
}

View Syntax::scriptLanguage() const {
    const auto tag = child(node);
    if (!valid(tag)) return {};
    for (unsigned i = 1; i < ts_node_named_child_count(tag); ++i) {
        const auto attribute = child(tag, i);
        const auto key = text(child(attribute));
        const auto value = unquote(text(child(attribute, 1)));
        if (key == "src") return {};
        if (key == "lang" || key == "type") {
            if (oneOf(value, {"ts", "typescript", "text/typescript"})) return "ts";
            if (value == "tsx") return "tsx";
            if (!oneOf(value, {"js", "jsx", "javascript", "module", "text/javascript", "application/javascript"})) return {};
        }
    }
    return "js";
}

std::optional<Symbol> Syntax::call(View pattern) const {
    const auto t = type(node);
    TSNode target{};
    if (oneOf(t, {"call_expression", "invocation_expression", "function_call_expression", "call"})) {
        target = field(node, "function");
        if (language == "ruby") target = field(node, "method");
        if (language == "kotlin" || language == "swift") target = child(node);
    } else if (oneOf(t, {"method_invocation", "member_call_expression", "scoped_call_expression",
                         "nullsafe_member_call_expression", "function_call", "command"})) target = field(node, "name");
    else if (t == "new_expression") target = field(node, "constructor");
    else return {};
    const auto name = simpleName(target);
    if (!valid(name) || text(name) != pattern || ts_node_has_error(node)) return {};
    const auto first = ts_node_start_point(node).row + 1 + rowOffset;
    return Symbol{"call", std::string(pattern), scope.path, compact(text(target)), first, lastRow(node) + rowOffset, scope.depth};
}

std::optional<Symbol> Syntax::definition() const {
    const auto t = type(node), p = type(parent);
    View kind;
    TSNode span = node, name{}, body{};
    View label, signature;
    std::string owner;
    const bool web = oneOf(language, {"js", "ts", "tsx"});
    const bool native = language == "cpp" || language == "c";

    if (language == "markdown") {
        if (t != "section" || !oneOf(type(child(node)), {"atx_heading", "setext_heading"})) return {};
        kind = "heading";
        signature = text(child(node));
        name = field(child(node), "heading_content");
        if (!valid(name)) name = child(child(node));
    } else if (language == "json" || language == "yaml" || language == "toml") {
        if (scope.depth) return {};
        if (language == "toml" && oneOf(t, {"table", "table_array_element"})) {
            kind = "section";
            name = child(node);
        } else if (oneOf(t, {"pair", "block_mapping_pair", "flow_pair"})) {
            if (language == "json" && type(outer) != "document") return {};
            kind = "key";
            name = field(node, "key");
            if (!valid(name) && language == "toml") name = child(node);
        } else return {};
        signature = text(name);
    } else if (language == "css") {
        if (t != "rule_set") return {};
        kind = "rule";
        name = child(node);
        signature = text(name);
    } else if (language == "html" || language == "component") {
        if (language == "component" || t != "element" || scope.depth >= 3) return {};
        kind = "tag";
        name = child(child(node));
        signature = text(name);
    } else if (native && oneOf(t, {"function_definition", "declaration", "field_declaration"})) {
        // A local direct initialization can parse as a function declarator.
        if (t == "declaration" && oneOf(scope.kind, {"method", "function", "constructor"})) return {};
        auto declarator = field(node, "declarator");
        for (int i = 0; i < 12 && oneOf(type(declarator), {"pointer_declarator", "reference_declarator"}); ++i) {
            auto nested = field(declarator, "declarator");
            declarator = valid(nested) ? nested : child(declarator);
        }
        if (type(declarator) != "function_declarator") return {};
        auto id = field(declarator, "declarator");
        owner = scope.path;
        for (int i = 0; i < 12 && type(id) == "qualified_identifier"; ++i) {
            const auto part = field(id, "scope");
            const auto base = type(part) == "template_type" ? field(part, "name") : part;
            if (!owner.empty()) owner += '.';
            owner += compact(text(base), 96);
            id = field(id, "name");
        }
        name = simpleName(id);
        kind = typeScope(scope.kind) || owner != scope.path ? "method" : "function";
        body = field(node, "body");
        if (t == "function_definition" && !valid(body)) body = find(node, {"try_statement"});
        if (const auto init = find(node, {"field_initializer_list"}); valid(init)) body = init;
    } else if (language == "python" && t == "assignment" && type(field(node, "right")) == "lambda") {
        name = field(node, "left");
        if (type(name) != "identifier") return {};
        kind = "function";
        body = field(field(node, "right"), "body");
        if (!valid(body)) return {};
    } else if (web && t == "export_statement" && !valid(field(node, "declaration"))) {
        name = field(node, "source");
        body = field(node, "value");
        if (valid(body)) {
            label = "default";
            if (const auto block = field(body, "body"); valid(block)) body = block;
        } else if (!valid(name)) name = find(node, {"export_clause"});
        kind = "export";
    } else if (web && oneOf(t, {"variable_declarator", "public_field_definition", "field_definition", "pair", "assignment_expression"})) {
        const auto value = field(node, t == "assignment_expression" ? "right" : "value");
        const auto vt = type(value);
        if (oneOf(vt, {"arrow_function", "function_expression", "generator_function"})) {
            kind = typeScope(scope.kind) || t == "pair" ? "method" : "function";
        } else if (vt == "class" || (vt == "object" && !oneOf(scope.kind, {"method", "function"}))) kind = vt;
        else if (type(outer) == "export_statement" && t == "variable_declarator") kind = "export";
        else return {};
        name = field(node, t == "pair" ? "key" : t == "assignment_expression" ? "left" : t == "field_definition" ? "property" : "name");
        if (type(name) == "member_expression") {
            owner = compact(text(field(name, "object")), 96);
            name = simpleName(name);
            kind = "method";
        }
        if (oneOf(p, {"lexical_declaration", "variable_declaration"}) && ts_node_named_child_count(parent) == 1)
            span = type(outer) == "export_statement" ? outer : parent;
        body = kind == "export" || vt == "object" ? value : field(value, "body");
        if (!valid(body)) return {};
    } else if (t == "type_spec" && language == "go") {
        const auto spec = field(node, "type");
        kind = type(spec) == "struct_type" ? "struct" : type(spec) == "interface_type" ? "interface" : "type";
        name = field(node, "name");
        if (kind != "type") body = spec;
        if (p == "type_declaration" && ts_node_named_child_count(parent) == 1) span = parent;
    } else {
        if (oneOf(t, {"class_definition", "class_declaration", "class_specifier", "abstract_class_declaration"}) ||
            (language == "ruby" && t == "class")) {
            kind = "class";
            if (language == "swift") kind = text(field(node, "declaration_kind"));
            if (language == "kotlin" && text(node).starts_with("interface ")) kind = "interface";
        } else if (oneOf(t, {"namespace_definition", "namespace_declaration", "internal_module", "file_scoped_namespace_declaration"})) kind = "namespace";
        else if (oneOf(t, {"mod_item", "module", "module_declaration"})) kind = "module";
        else if (oneOf(t, {"struct_specifier", "struct_item", "struct_declaration", "union_specifier", "union_item"})) kind = "struct";
        else if (oneOf(t, {"enum_specifier", "enum_item", "enum_declaration"})) kind = "enum";
        else if (t == "object_declaration") kind = "object";
        else if (t == "interface_declaration") kind = "interface";
        else if (t == "protocol_declaration") kind = "protocol";
        else if (t == "record_declaration") kind = "record";
        else if (oneOf(t, {"trait_item", "trait_declaration"})) kind = "trait";
        else if (t == "impl_item") kind = "impl";
        else if (oneOf(t, {"constructor_declaration", "init_declaration", "secondary_constructor"})) kind = "constructor";
        else if (oneOf(t, {"method_definition", "method_declaration", "method_signature", "abstract_method_signature", "method_elem",
                           "method", "singleton_method", "protocol_function_declaration"})) kind = "method";
        else if (oneOf(t, {"function_definition", "function_declaration", "function_signature", "function_item", "function_signature_item",
                           "generator_function_declaration", "local_function_statement"})) kind = typeScope(scope.kind) ? "method" : "function";
        else if (oneOf(t, {"type_alias_declaration", "alias_declaration", "type_item", "type_alias", "typealias_declaration"})) kind = "type";
        else return {};
        name = field(node, t == "impl_item" ? "type" : "name");
        if (kind == "namespace" && !valid(name) && language == "cpp") label = "(anonymous)";
        if (type(name) == "generic_type") name = child(name);
        if (kind == "constructor" && !valid(name)) label = scope.name;
        if (language == "go" && t == "method_declaration") {
            auto receiver = field(child(field(node, "receiver")), "type");
            if (type(receiver) == "pointer_type") receiver = child(receiver);
            owner = compact(text(type(receiver) == "generic_type" ? child(receiver) : receiver), 96);
        }
        if (language == "lua" && type(name) == "method_index_expression") {
            owner = compact(text(child(name)), 96);
            name = simpleName(name);
            kind = "method";
        }
        body = field(node, "body");
        if (language == "kotlin") body = find(node, {"class_body", "enum_class_body", "function_body", "block"});
        if (kind == "type") body = field(node, "value");
        if (native && !valid(body) && !oneOf(p, {"translation_unit", "declaration_list", "field_declaration_list"})) return {};
        if (native && p == "type_definition" && valid(body)) {
            span = parent;
            if (!valid(name)) {
                name = field(parent, "declarator");
                signature = text(name);
            }
        }
    }

    if (label.empty()) label = unquote(text(name));
    if (label.empty() || (valid(name) && ts_node_has_error(name))) return {};
    if (owner.empty()) owner = scope.path;
    if (oneOf(p, {"decorated_definition", "template_declaration", "export_statement"})) span = parent;
    const auto startNode = valid(prefix) ? prefix : span;
    if (signature.empty()) {
        const auto start = ts_node_start_byte(startNode);
        const auto end = valid(body) ? ts_node_start_byte(body) : ts_node_end_byte(span);
        if (end <= start || (ts_node_has_error(node) && (!valid(body) || !ts_node_has_error(body)))) return {};
        signature = source.substr(start, end - start);
    }
    return Symbol{std::string(kind), compact(label, 96), std::move(owner), compact(signature),
                  ts_node_start_point(startNode).row + 1 + rowOffset, lastRow(span) + rowOffset, scope.depth};
}
}
