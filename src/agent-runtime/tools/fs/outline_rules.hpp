#ifndef SOS_OUTLINE_RULES_HPP
#define SOS_OUTLINE_RULES_HPP

#include "outline.hpp"
#include <tree_sitter/api.h>

namespace outline {
using Grammar = const TSLanguage* (*)();
struct Scope {
    std::string path, kind, name;
    std::size_t depth = 0;
};

// A node and its surrounding syntax in one (possibly embedded) source buffer.
struct Syntax {
    std::string_view language, source;
    TSNode node, parent, outer;
    const Scope& scope;
    std::size_t rowOffset;
    TSNode prefix{};

    std::string_view text(TSNode part) const;
    std::optional<Symbol> definition() const;
    std::optional<Symbol> call(std::string_view pattern) const;
    std::string_view scriptLanguage() const;
};
}

#endif
