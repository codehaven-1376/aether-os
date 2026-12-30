package com.aetheros.jnillm

/**
 * GBNF grammar constraining local-LLM output to the action JSON contract.
 *
 * Interface-only for now: this string is handed to llama.cpp's grammar sampler
 * when the native inference engine lands, so the model *cannot* emit keys or
 * enum values outside the contract instead of merely being asked not to.
 * Grammar-constrained decoding complements [StrictActionParser]; it never
 * replaces it — bounds sanity, expiry and confidence are still checked after
 * generation, because a grammar cannot express them.
 *
 * Keep the key set and enum values in sync with core-common's ActionContract.
 */
object GbnfGrammar {

    val ACTION_JSON_GRAMMAR: String = """
        root ::= ws action ws

        action ::= "{" ws
          "\"schema_version\"" ws ":" ws integer ws "," ws
          "\"request_id\"" ws ":" ws string ws "," ws
          "\"ts_ms\"" ws ":" ws integer ws "," ws
          "\"expiry_ms\"" ws ":" ws integer ws "," ws
          "\"package_name\"" ws ":" ws string ws "," ws
          "\"screen_hash_before\"" ws ":" ws integer ws "," ws
          "\"expected_postcondition\"" ws ":" ws string ws "," ws
          "\"gesture\"" ws ":" ws gesture ws "," ws
          "\"target_bounds\"" ws ":" ws bounds ws "," ws
          "\"source\"" ws ":" ws source ws "," ws
          "\"confidence\"" ws ":" ws confidence ws "," ws
          "\"verified_pre_bounds\"" ws ":" ws boolean
          ws "}"

        gesture ::= "\"tap\"" | "\"long_press\"" | "\"swipe_up\"" | "\"swipe_down\""
                  | "\"back\"" | "\"home\""

        source ::= "\"reflex\"" | "\"local_llm\"" | "\"cloud_swarm\"" | "\"user\""

        bounds ::= "{" ws
          "\"left\"" ws ":" ws integer ws "," ws
          "\"top\"" ws ":" ws integer ws "," ws
          "\"right\"" ws ":" ws integer ws "," ws
          "\"bottom\"" ws ":" ws integer
          ws "}"

        confidence ::= "0" ("." [0-9]+)? | "1" ("." "0"+)?
        boolean ::= "true" | "false"
        integer ::= "-"? [0-9]+
        string ::= "\"" ([^"\\] | "\\" .)* "\""
        ws ::= [ \t\n]*
    """.trimIndent()
}
