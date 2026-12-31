package dev.algospider.agent.syntax

import io.github.dingyi222666.monarch.common.*
import io.github.dingyi222666.monarch.loader.dsl.*
import io.github.dingyi222666.monarch.types.IMonarchLanguage

internal object CustomSyntaxLanguages {

    val JsonLanguage: IMonarchLanguage by lazy {
        buildMonarchLanguage {
            tokenPostfix = ".json"
            defaultToken = ""
            tokenizer {
                root {
                    include("@whitespace")
                    "\"(?:[^\"\\\\]|\\\\.)*\"(?=\\s*:)".token("attribute.name")
                    "\"(?:[^\"\\\\]|\\\\.)*\"".token("string")
                    "-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?".token("number")
                    "\\b(?:true|false|null)\\b".token("keyword")
                    "[{}\\[\\]]".token("@brackets")
                    "[:,]".token("delimiter")
                }
                whitespace {
                    "[ \\t\\r\\n]+".token("white")
                    "\\/\\/.*\$".token("comment")
                    "\\/\\*".action("comment").state("@comment")
                }
                comment {
                    "[^/*]+".token("comment")
                    "\\*\\/".action("comment").state("@pop")
                    "[/*]".token("comment")
                }
            }
        }
    }

    val TomlLanguage: IMonarchLanguage by lazy {
        buildMonarchLanguage {
            tokenPostfix = ".toml"
            defaultToken = ""
            tokenizer {
                root {
                    "#.*\$".token("comment")
                    "^\\s*\\[\\[?[^\\]]+\\]?\\]".token("type.identifier")
                    "[A-Za-z0-9_.-]+(?=\\s*=)".token("attribute.name")
                    "\"\"\"".action("string").state("@tripleDouble")
                    "'''".action("string").state("@tripleSingle")
                    "\"(?:[^\"\\\\]|\\\\.)*\"".token("string")
                    "'(?:[^'\\\\]|\\\\.)*'".token("string")
                    "\\b(?:true|false)\\b".token("keyword")
                    "-?\\d+(?:[._]\\d+)*(?:[eE][+-]?\\d+)?".token("number")
                    "[{}\\[\\]]".token("@brackets")
                    "[=,]".token("delimiter")
                    "[ \\t\\r\\n]+".token("white")
                }
                "tripleDouble" rules
                    {
                        "[^\"]+".token("string")
                        "\"\"\"".action("string").state("@pop")
                        "\"".token("string")
                    }
                "tripleSingle" rules
                    {
                        "[^']+".token("string")
                        "'''".action("string").state("@pop")
                        "'".token("string")
                    }
            }
        }
    }

    val StarlarkLanguage: IMonarchLanguage by lazy {
        buildMonarchLanguage {
            tokenPostfix = ".rules"
            defaultToken = ""
            keywords(
                "and",
                "break",
                "continue",
                "def",
                "elif",
                "else",
                "for",
                "if",
                "in",
                "load",
                "not",
                "or",
                "pass",
                "return",
                "True",
                "False",
                "None",
            )
            tokenizer {
                root {
                    "#.*\$".token("comment")
                    "\"\"\"".action("string").state("@tripleDouble")
                    "'''".action("string").state("@tripleSingle")
                    "\"(?:[^\"\\\\]|\\\\.)*\"".token("string")
                    "'(?:[^'\\\\]|\\\\.)*'".token("string")
                    "\\b(?:prefix_rule|network_rule)\\b".token("type.identifier")
                    "[A-Za-z_][\\w]*(?=\\s*=)".token("attribute.name")
                    "[A-Za-z_][\\w]*"
                        .action {
                            cases {
                                "@keywords" and "keyword"
                                "@default" and "identifier"
                            }
                        }
                    "\\d+(?:\\.\\d+)?".token("number")
                    "[()\\[\\]{}]".token("@brackets")
                    "[=,+:*]".token("delimiter")
                    "[ \\t\\r\\n]+".token("white")
                }
                "tripleDouble" rules
                    {
                        "[^\"]+".token("string")
                        "\"\"\"".action("string").state("@pop")
                        "\"".token("string")
                    }
                "tripleSingle" rules
                    {
                        "[^']+".token("string")
                        "'''".action("string").state("@pop")
                        "'".token("string")
                    }
            }
        }
    }

    val IniConfigLanguage: IMonarchLanguage by lazy {
        buildMonarchLanguage {
            tokenPostfix = ".ini"
            defaultToken = ""
            tokenizer {
                root {
                    "[#;!].*\$".token("comment")
                    "^\\s*\\[[^\\]]+\\]".token("type.identifier")
                    "[A-Za-z0-9_.*-]+(?=\\s*[=:])".token("attribute.name")
                    "\"(?:[^\"\\\\]|\\\\.)*\"".token("string")
                    "'(?:[^'\\\\]|\\\\.)*'".token("string")
                    "\\b(?:true|false|yes|no|on|off)\\b".token("keyword")
                    "-?\\d+(?:\\.\\d+)?".token("number")
                    "[=:]".token("delimiter")
                    "[ \\t\\r\\n]+".token("white")
                }
            }
        }
    }

    val DiffLanguage: IMonarchLanguage by lazy {
        buildMonarchLanguage {
            tokenPostfix = ".diff"
            defaultToken = ""
            tokenizer {
                root {
                    "^diff\\s.*\$".token("metatag")
                    "^(?:index|new file mode|deleted file mode|rename from|rename to).*\$".token("metatag")
                    "^---\\s.*\$".token("metatag.diff.header")
                    "^\\+\\+\\+\\s.*\$".token("metatag.diff.header")
                    "^@@.*@@.*\$".token("keyword.diff.hunk")
                    "^\\+.*\$".token("attribute.value.diff.inserted")
                    "^-.*\$".token("attribute.value.diff.deleted")
                }
            }
        }
    }

    val PlainTextLanguage: IMonarchLanguage by lazy {
        buildMonarchLanguage {
            tokenPostfix = ".txt"
            defaultToken = ""
            tokenizer { root { ".*".token("text") } }
        }
    }
}
