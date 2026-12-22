include(FetchContent)
if(POLICY CMP0135)
    cmake_policy(SET CMP0135 NEW)
endif()

# Use the generated C sources, not the upstream build systems or code generators.
function(sos_tree_sitter_source output repository tag sha256)
    get_filename_component(package "${repository}" NAME)
    string(REPLACE "-" "_" dep "${package}")
    FetchContent_Declare(${dep}
        URL "https://codeload.github.com/${repository}/tar.gz/refs/tags/${tag}"
        URL_HASH "SHA256=${sha256}"
        SOURCE_SUBDIR unused
    )
    FetchContent_MakeAvailable(${dep})
    set(root "${${dep}_SOURCE_DIR}")
    set(${output} "${root}" PARENT_SCOPE)

    if(EXISTS "${root}/LICENSE.md")
        file(READ "${root}/LICENSE.md" license)
    else()
        file(READ "${root}/LICENSE" license)
    endif()
    string(APPEND notices "${repository} ${tag}\n\n${license}\n\n")
    set(notices "${notices}" PARENT_SCOPE)
endfunction()

set(notices "")
sos_tree_sitter_source(tree_sitter_SOURCE_DIR tree-sitter/tree-sitter v0.25.10
    ad5040537537012b16ef6e1210a572b927c7cdc2b99d1ee88d44a7dcdc3ff44c)
file(READ "${tree_sitter_SOURCE_DIR}/lib/src/unicode/LICENSE" unicode_license)
string(APPEND notices "Tree-sitter Unicode support\n\n${unicode_license}\n\n")

add_library(sos-tree-sitter STATIC "${tree_sitter_SOURCE_DIR}/lib/src/lib.c")
target_include_directories(sos-tree-sitter PUBLIC "${tree_sitter_SOURCE_DIR}/lib/include"
    PRIVATE "${tree_sitter_SOURCE_DIR}/lib/src")
set_target_properties(sos-tree-sitter PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON)
# Tree-sitter's generic array helpers alias typed arrays. GCC can miscompile
# the parser under strict aliasing, causing even simple Bash input to crash on ARM64.
target_compile_options(sos-tree-sitter PRIVATE $<$<C_COMPILER_ID:GNU>:-fno-strict-aliasing>)

sos_tree_sitter_source(tree_sitter_bash_SOURCE_DIR tree-sitter/tree-sitter-bash v0.25.0
    9d6bad618e712b51ff060515b0ce6872e33727148f35becb8aa3ad80044c2348)
add_library(sos-tree-sitter-bash STATIC
    "${tree_sitter_bash_SOURCE_DIR}/src/parser.c"
    "${tree_sitter_bash_SOURCE_DIR}/src/scanner.c")
target_include_directories(sos-tree-sitter-bash PRIVATE "${tree_sitter_bash_SOURCE_DIR}/src")
set_target_properties(sos-tree-sitter-bash PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON)

function(sos_outline_grammar repository tag sha256)
    sos_tree_sitter_source(root "${repository}" "${tag}" "${sha256}")
    set(notices "${notices}" PARENT_SCOPE)
    set(variants ${ARGN})
    if(NOT variants)
        set(variants .)
    endif()
    foreach(variant IN LISTS variants)
        set(src "${root}/${variant}/src")
        set(sources "${src}/parser.c")
        if(EXISTS "${src}/scanner.c")
            list(APPEND sources "${src}/scanner.c")
        endif()
        # Each generator version ships its own tree_sitter/parser.h.
        set_source_files_properties(${sources} PROPERTIES INCLUDE_DIRECTORIES "${src}")
        target_sources(sos-tree-sitter PRIVATE ${sources})
    endforeach()
endfunction()

sos_outline_grammar(tree-sitter/tree-sitter-c v0.24.2
    2eeb4db31f8fa0865e45488503d13403923bcb485a1bdb637abff8c42dd97364)
sos_outline_grammar(tree-sitter/tree-sitter-cpp v0.23.4
    7a2c55afe3028f4105f25762ea58cc16537d1f5a1dcd9cca90410b3cd5d46051)
sos_outline_grammar(tree-sitter/tree-sitter-c-sharp v0.23.5
    9628b164369071019368618bdefa446f0aab8acaac47b75d5dfb209e93b8903b)
sos_outline_grammar(tree-sitter/tree-sitter-rust v0.24.2
    061e90a539a55a6aa65dceb0ad6425c50ab1a6e3e6d4ba430e2795ed4550f10e)
sos_outline_grammar(tree-sitter/tree-sitter-go v0.25.0
    2dc241b97872c53195e01b86542b411a3c1a6201d9c946c78d5c60c063bba1ef)
sos_outline_grammar(tree-sitter/tree-sitter-java v0.23.5
    cb199e0faae4b2c08425f88cbb51c1a9319612e7b96315a174a624db9bf3d9f0)
sos_outline_grammar(tree-sitter-grammars/tree-sitter-kotlin v1.1.0
    3c36bd5627fff38e4323ebead1f7e86e6d1727f0353618d1c976fea88260ba90)
sos_outline_grammar(alex-pinkus/tree-sitter-swift 0.7.3-with-generated-files
    e2e84d3b97cf6a0afbcab793c4910123da92a34c395b09cc8d0880562a21e956)
sos_outline_grammar(tree-sitter/tree-sitter-javascript v0.25.0
    9712fc283d3dc01d996d20b6392143445d05867a7aad76fdd723824468428b86)
sos_outline_grammar(tree-sitter/tree-sitter-typescript v0.23.2
    2c4ce711ae8d1218a3b2f899189298159d672870b5b34dff5d937bed2f3e8983 typescript tsx)
sos_outline_grammar(tree-sitter/tree-sitter-python v0.25.0
    4609a3665a620e117acf795ff01b9e965880f81745f287a16336f4ca86cf270c)
sos_outline_grammar(tree-sitter/tree-sitter-ruby v0.23.1
    e7e49577ddc1f2de8e42d42353b477e338c15bbb95b2558e123ddc13d88789f0)
sos_outline_grammar(tree-sitter/tree-sitter-php v0.24.2
    0e73ad63dda67ac12c0e012726a4e1a9811c26b020a0a2dea3e889f8246d9cf4 php)
sos_outline_grammar(tree-sitter-grammars/tree-sitter-lua v0.4.1
    cef44b8773bde69d427b5e50ca95e417c86c0be91caa37a6782c90d6f529da70)
sos_outline_grammar(tree-sitter/tree-sitter-html v0.23.2
    21fa4f2d4dcb890ef12d09f4979a0007814f67f1c7294a9b17b0108a09e45ef7)
sos_outline_grammar(tree-sitter/tree-sitter-css v0.25.0
    03965344d8c0435dc54fb45b281578420bb7db8b99df4d34e7e74105a274cb79)
sos_outline_grammar(tree-sitter/tree-sitter-json v0.24.8
    acf6e8362457e819ed8b613f2ad9a0e1b621a77556c296f3abea58f7880a9213)
sos_outline_grammar(tree-sitter-grammars/tree-sitter-yaml v0.7.2
    aeaff5731bb8b66c7054c8aed33cd5edea5f4cd2ac71654f3f6c2ba2073d8fac)
sos_outline_grammar(tree-sitter-grammars/tree-sitter-toml v0.7.0
    7d52a7d4884f307aabc872867c69084d94456d8afcdc63b0a73031a8b29036dc)
sos_outline_grammar(tree-sitter-grammars/tree-sitter-markdown v0.5.2
    122be47d4a50ac75a4f6861a17c3c88144197e0949f5d83ca917f2382b37761b tree-sitter-markdown)

file(GENERATE OUTPUT "${PROJECT_BINARY_DIR}/tree-sitter-notices.txt" CONTENT "${notices}")
