package com.example.feeder.discovery

/**
 * Category-aware suffix guard for all discovery queries.
 *
 * Every fallback topic belongs to a concrete domain category whose suffix list
 * is curated for that domain, so cross-domain nonsense (for example
 * "cuttlefish tutorial", "neural network gameplay", "esp32 highlights") can
 * never be generated. Open/user topics that do not resolve to a known domain
 * fall back to safe universal suffixes (never gameplay/tutorial).
 *
 * Weird/unexpected modifiers are a separate, explicitly-tracked layer used by
 * the fallback discovery pool for surprising-but-searchable combinations
 * ("cursed soldering iron build", "obscure medieval history documentary") while
 * preserving the same category suffix coherence underneath.
 *
 * Pure JVM and deterministic.
 */
object TopicSuffixPolicy {

    private val WHITESPACE = Regex("\\s+")

    /** Universal, domain-safe suffixes for open/unknown topics. */
    val UNIVERSAL_SUFFIXES: List<String> = listOf(
        "explained",
        "documentary",
        "behind the scenes",
        "deep dive",
        "pov",
        "story",
        "clips",
        "edit",
        "breakdown",
        "history",
    )

    /** Curated weird/unexpected universal modifiers. */
    val WEIRD_MODIFIERS: List<String> = listOf(
        "weird",
        "cursed",
        "obscure",
        "bizarre",
        "forgotten",
        "rare",
        "underground",
        "unexplained",
        "iceberg",
        "rabbit hole",
        "liminal",
        "oddly satisfying",
        "fail",
        "gone wrong",
        "secret",
        "lost footage",
        "fever dream",
        "chaotic",
        "untold",
        "absurd",
        "retro",
        "vintage",
        "miniature",
        "giant",
        "glitch",
    )

    /** Domain-appropriate suffix lists, one per topic category. */
    val CATEGORY_SUFFIXES: Map<String, List<String>> = mapOf(
        "Craft & DIY" to listOf(
            "timelapse", "making", "process", "restoration", "build", "diy",
            "workshop", "satisfying", "technique", "guide",
        ),
        "Food & Cooking" to listOf(
            "recipe", "street food", "technique", "taste test", "kitchen",
            "cooking", "plating", "food tour", "process", "asmr",
        ),
        "Science" to listOf(
            "experiment", "explained", "teardown", "build", "demo", "benchmark",
            "documentary", "demonstration", "slow motion", "analysis",
        ),
        "Nature & Wildlife" to listOf(
            "wildlife", "footage", "encounter", "behavior", "documentary",
            "sounds", "close up", "slow motion", "migration", "habitat",
        ),
        "Space" to listOf(
            "launch", "mission", "documentary", "explained", "timelapse",
            "footage", "simulation", "breakdown", "close up", "discovery",
        ),
        "Engineering" to listOf(
            "build", "teardown", "explained", "experiment", "process",
            "restoration", "test", "demonstration", "workshop", "documentary",
        ),
        "Music" to listOf(
            "live", "performance", "session", "breakdown", "cover", "rehearsal",
            "tutorial", "acoustic", "remix", "concert",
        ),
        "Art & Design" to listOf(
            "timelapse", "process", "making", "tutorial", "technique",
            "speedpaint", "showcase", "breakdown", "portfolio", "close up",
        ),
        "Sports & Movement" to listOf(
            "highlights", "match", "breakdown", "training", "run", "challenge",
            "technique", "slow motion", "drills", "competition",
        ),
        "Gaming" to listOf(
            "gameplay", "walkthrough", "speedrun", "clutch", "mod", "boss fight",
            "clips", "shorts", "tips", "build", "challenge", "reaction", "lore",
        ),
        "Tech" to listOf(
            "teardown", "build", "review", "benchmark", "setup", "explained",
            "tutorial", "restoration", "experiment", "comparison", "demo", "guide",
        ),
        "History" to listOf(
            "documentary", "story", "archive", "map", "explained", "deep dive",
            "timeline", "analysis", "excavation",
        ),
        "Travel & Places" to listOf(
            "walking tour", "travel vlog", "guide", "night walk", "food tour",
            "documentary", "timelapse", "aerial", "street tour", "story",
        ),
        "Fitness & Health" to listOf(
            "workout", "routine", "training", "form breakdown", "tips",
            "challenge", "explained", "mobility", "coach", "progression",
        ),
        "Transport" to listOf(
            "review", "teardown", "restoration", "rebuild", "test drive",
            "documentary", "walkaround", "tour", "explained", "build", "comparison",
        ),
        "Animals & Pets" to listOf(
            "training", "behavior", "care", "close up", "documentary", "footage",
            "rescue", "feeding", "grooming",
        ),
        "Comedy" to listOf(
            "sketch", "stand up", "bits", "prank", "compilation", "clips",
            "shorts", "parody", "improv", "reaction",
        ),
        "Film & TV" to listOf(
            "scene breakdown", "behind the scenes", "analysis", "documentary",
            "clips", "trailer", "review", "commentary", "edit", "explained",
        ),
        "Books & Words" to listOf(
            "reading", "review", "analysis", "explanation", "recitation",
            "discussion", "history", "adaptation", "behind the scenes", "deep dive",
        ),
        "Mind & Puzzles" to listOf(
            "solve", "solution", "explained", "tutorial", "walkthrough",
            "challenge", "trick", "breakdown", "world record", "strategy",
        ),
        "Home & Garden" to listOf(
            "makeover", "transformation", "tour", "build", "process", "timelapse",
            "before and after", "gardening", "renovation", "guide",
        ),
        "Water & Ocean" to listOf(
            "footage", "dive", "documentary", "underwater", "expedition",
            "encounter", "technique", "guide", "exploration", "close up",
        ),
        "Extreme & Stunts" to listOf(
            "attempt", "record", "pov", "footage", "documentary", "highlights",
            "breakdown", "challenge", "close call", "slow motion",
        ),
        "Culture & Traditions" to listOf(
            "documentary", "explained", "history", "process", "ceremony",
            "tour", "story", "craft", "technique", "behind the scenes",
        ),
        "Machines & Workshop" to listOf(
            "restoration", "teardown", "rebuild", "repair", "build", "process",
            "workshop", "tour", "explained", "machining",
        ),
        "Photography" to listOf(
            "tutorial", "behind the scenes", "breakdown", "comparison", "review",
            "guide", "timelapse", "process", "tips", "showcase",
        ),
        "Textiles & Fiber" to listOf(
            "tutorial", "pattern", "process", "timelapse", "making", "technique",
            "diy", "guide", "showcase", "restoration",
        ),
        "Food Science" to listOf(
            "experiment", "explained", "taste test", "process", "science",
            "test", "breakdown", "documentary", "recipe", "comparison",
        ),
        "Everyday Physics" to listOf(
            "experiment", "explained", "demonstration", "slow motion", "build",
            "challenge", "test", "science", "breakdown", "documentary",
        ),
        "Astronomy" to listOf(
            "explained", "documentary", "timelapse", "footage", "discovery",
            "guide", "simulation", "observation", "tour", "breakdown",
        ),
    )

    /**
     * Sub-topic suffix allowlists for topics whose broad category contains
     * unrelated activities (tea vs cooking, cleaning vs gardening, fibre arts
     * vs equipment restoration, celestial observation vs launches, etc.).
     * Entries are intersected with the category's curated list in
     * [suffixesFor], so an allowlist can only narrow, never broaden.
     */
    private val TOPIC_SUFFIX_ALLOWLIST: Map<String, Set<String>> = mapOf(
        // Food & Cooking: beverages, sculpture and technique topics
        "tea ceremony" to setOf("technique", "taste test", "process", "asmr"),
        "latte art" to setOf("technique", "taste test", "kitchen", "plating", "process", "asmr"),
        "coffee roasting" to setOf("technique", "taste test", "kitchen", "process", "asmr"),
        "coffee brewing" to setOf("recipe", "technique", "taste test", "kitchen", "process", "asmr"),
        "ice carving" to setOf("technique", "plating", "process", "asmr"),
        "sugar sculpture" to setOf("technique", "plating", "process", "taste test", "asmr"),
        "knife skills" to setOf("technique", "kitchen", "process", "asmr", "guide"),
        "sourdough" to setOf("recipe", "technique", "taste test", "kitchen", "process", "asmr"),
        "bread making" to setOf("recipe", "technique", "taste test", "kitchen", "process", "asmr"),
        "pizza making" to setOf(
            "recipe", "technique", "taste test", "kitchen", "plating", "process", "asmr",
            "street food", "food tour",
        ),
        "cake decorating" to setOf("recipe", "technique", "taste test", "kitchen", "plating", "process", "asmr"),
        "cheese making" to setOf("recipe", "technique", "taste test", "kitchen", "process", "asmr"),
        "fermentation" to setOf("recipe", "technique", "taste test", "kitchen", "process", "asmr"),
        "pickling" to setOf("recipe", "technique", "taste test", "kitchen", "process", "asmr"),
        "home canning" to setOf("recipe", "technique", "taste test", "kitchen", "process", "asmr"),
        "chocolate work" to setOf("recipe", "technique", "taste test", "kitchen", "plating", "process", "asmr"),
        "food styling" to setOf("recipe", "technique", "taste test", "kitchen", "plating", "process", "asmr"),
        "molecular gastronomy" to setOf(
            "recipe", "technique", "taste test", "kitchen", "plating", "process", "food tour", "asmr",
        ),
        // Home & Garden: interior/cleaning/camping are not gardening
        "interior design" to setOf(
            "makeover", "transformation", "tour", "process", "before and after", "renovation", "guide",
        ),
        "cleaning tips" to setOf(
            "makeover", "transformation", "process", "timelapse", "before and after", "guide",
        ),
        "restoration cleaning" to setOf("process", "timelapse", "before and after", "guide"),
        "carpet cleaning" to setOf("process", "timelapse", "before and after", "guide"),
        "pressure washing" to setOf("process", "timelapse", "before and after", "guide"),
        "sari draping" to setOf(
            "documentary", "explained", "history", "process", "ceremony", "story",
            "craft", "technique", "behind the scenes",
        ),
        "declutter" to setOf(
            "makeover", "transformation", "process", "timelapse", "before and after", "guide",
        ),
        "camping" to setOf("tour", "process", "timelapse", "guide", "transformation"),
        "ikebana" to setOf("process", "timelapse", "tour", "guide"),
        // Nature & Wildlife: non-animal/environmental topics
        "mushroom hunting" to setOf("footage", "documentary", "close up", "encounter", "habitat"),
        "mycology" to setOf("documentary", "footage", "close up", "slow motion", "habitat"),
        "foraging" to setOf("footage", "documentary", "close up", "slow motion", "encounter", "habitat"),
        "storm chasing" to setOf("footage", "documentary", "encounter", "sounds", "close up", "slow motion"),
        "aurora" to setOf("footage", "documentary", "close up", "slow motion"),
        "volcano" to setOf("footage", "documentary", "encounter", "sounds", "close up", "slow motion"),
        "lava flow" to setOf("footage", "documentary", "sounds", "close up", "slow motion"),
        "coral reef" to setOf(
            "wildlife", "footage", "encounter", "behavior", "documentary", "sounds",
            "close up", "slow motion", "habitat",
        ),
        "bioluminescence" to setOf(
            "footage", "encounter", "behavior", "documentary", "close up", "slow motion", "habitat",
        ),
        "fireflies" to setOf(
            "wildlife", "footage", "encounter", "behavior", "documentary", "close up",
            "slow motion", "habitat",
        ),
        // Space: observations vs missions/launches
        "astronomy" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown", "discovery",
        ),
        "telescope" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown",
            "close up", "discovery",
        ),
        "astrophotography" to setOf(
            "documentary", "explained", "timelapse", "footage", "breakdown", "close up", "discovery",
        ),
        "star trails" to setOf(
            "documentary", "explained", "timelapse", "footage", "breakdown", "close up", "discovery",
        ),
        "milky way" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown",
            "close up", "discovery",
        ),
        "nebula" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown",
            "close up", "discovery",
        ),
        "galaxy photos" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown",
            "close up", "discovery",
        ),
        "iss tour" to setOf("documentary", "explained", "footage", "simulation", "breakdown", "close up", "discovery"),
        "rocket landing" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown",
            "close up", "discovery",
        ),
        "spacewalk" to setOf(
            "launch", "mission", "documentary", "explained", "footage", "simulation",
            "breakdown", "close up", "discovery",
        ),
        "mars rover" to setOf(
            "launch", "mission", "documentary", "explained", "timelapse", "footage",
            "simulation", "breakdown", "close up", "discovery",
        ),
        "jupiter" to setOf(
            "mission", "documentary", "explained", "timelapse", "footage", "simulation",
            "breakdown", "close up", "discovery",
        ),
        "saturn rings" to setOf(
            "mission", "documentary", "explained", "timelapse", "footage", "simulation",
            "breakdown", "close up", "discovery",
        ),
        "solar eclipse" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown",
            "close up", "discovery",
        ),
        "lunar eclipse" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown",
            "close up", "discovery",
        ),
        "meteor shower" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown",
            "close up", "discovery",
        ),
        "star party" to setOf(
            "documentary", "explained", "timelapse", "footage", "simulation", "breakdown",
            "close up", "discovery",
        ),
        "planetarium" to setOf("documentary", "explained", "simulation", "breakdown", "close up", "discovery"),
        "space history" to setOf(
            "launch", "mission", "documentary", "explained", "footage", "simulation",
            "breakdown", "close up", "discovery",
        ),
        // Engineering: construction/operations vs restoration
        "civil engineering" to setOf("build", "explained", "experiment", "process", "test", "demonstration", "workshop", "documentary"),
        "bridge construction" to setOf("explained", "experiment", "process", "test", "demonstration", "workshop", "documentary"),
        "dam engineering" to setOf("explained", "experiment", "process", "test", "demonstration", "workshop", "documentary"),
        "tunnel boring" to setOf("explained", "experiment", "process", "test", "demonstration", "documentary"),
        "crane operation" to setOf("explained", "process", "test", "demonstration", "documentary"),
        "concrete pouring" to setOf("explained", "process", "test", "demonstration", "documentary"),
        "3d scanning" to setOf("explained", "experiment", "process", "test", "demonstration", "workshop", "documentary"),
        "linear motor" to setOf("build", "teardown", "explained", "experiment", "process", "test", "demonstration", "workshop", "documentary"),
        "pcb assembly" to setOf("build", "explained", "experiment", "process", "test", "demonstration", "workshop", "documentary"),
        "home lab" to setOf("build", "teardown", "explained", "experiment", "process", "test", "demonstration", "workshop", "documentary"),
        "underground tunnels" to setOf("explained", "experiment", "process", "test", "demonstration", "workshop", "documentary"),
        // Film & TV: design/making vs review/trailers
        "lost media" to setOf(
            "scene breakdown", "analysis", "documentary", "clips", "trailer", "review",
            "commentary", "explained",
        ),
        "puppet making" to setOf(
            "scene breakdown", "behind the scenes", "analysis", "documentary", "clips",
            "edit", "explained", "commentary",
        ),
        "creature design" to setOf(
            "scene breakdown", "behind the scenes", "analysis", "documentary", "clips",
            "edit", "explained", "commentary",
        ),
        "set design" to setOf(
            "scene breakdown", "behind the scenes", "analysis", "documentary", "clips",
            "edit", "explained", "commentary",
        ),
        // Gaming: non-gameplay meta topics
        "game dev" to setOf(
            "gameplay", "speedrun", "build", "clips", "shorts", "tips", "challenge", "reaction", "mod",
        ),
        "game design" to setOf("clips", "shorts", "tips", "challenge", "reaction", "lore"),
        "speedrun history" to setOf(
            "gameplay", "speedrun", "clutch", "clips", "shorts", "tips", "build", "challenge", "reaction",
        ),
        "cosplay" to setOf(
            "build", "clips", "shorts", "tips", "challenge", "reaction", "boss fight",
        ),
        "cosplay armor" to setOf(
            "build", "clips", "shorts", "tips", "challenge", "reaction",
        ),
        "pinball" to setOf(
            "gameplay", "walkthrough", "speedrun", "clutch", "mod", "clips", "shorts",
            "tips", "build", "challenge", "reaction",
        ),
        "flight sim" to setOf(
            "gameplay", "walkthrough", "mod", "clips", "shorts", "tips", "build", "challenge",
            "reaction",
        ),
        "racing sim" to setOf(
            "gameplay", "walkthrough", "mod", "clips", "shorts", "tips", "build", "challenge",
            "reaction",
        ),
        // Tech: software/network vs hardware restoration
        "programming" to setOf(
            "build", "review", "benchmark", "setup", "explained", "tutorial", "experiment",
            "comparison", "demo", "guide",
        ),
        "live coding" to setOf(
            "build", "setup", "explained", "tutorial", "comparison", "demo", "guide",
        ),
        "terminal tips" to setOf("review", "setup", "explained", "tutorial", "comparison", "demo", "guide"),
        "self hosting" to setOf(
            "build", "review", "benchmark", "setup", "explained", "tutorial", "experiment",
            "comparison", "demo", "guide",
        ),
        "network setup" to setOf(
            "build", "review", "benchmark", "setup", "explained", "tutorial", "experiment",
            "comparison", "demo", "guide",
        ),
        "server rack" to setOf(
            "build", "review", "benchmark", "setup", "explained", "tutorial", "experiment",
            "comparison", "demo", "guide",
        ),
        // History: excavation only for archaeology/paleontology/shipwreck
        "medieval combat" to setOf("documentary", "story", "archive", "map", "explained", "deep dive", "timeline", "analysis"),
        "medieval manuscript" to setOf("documentary", "story", "archive", "map", "explained", "deep dive", "timeline", "analysis"),
        "wwii archive" to setOf("documentary", "story", "archive", "map", "explained", "deep dive", "timeline", "analysis"),
        "restoration archive" to setOf("documentary", "story", "archive", "explained", "deep dive", "timeline", "analysis"),
        "darkroom printing" to setOf("documentary", "story", "archive", "explained", "deep dive", "timeline", "analysis"),
        "printing press" to setOf("documentary", "story", "archive", "map", "explained", "deep dive", "timeline", "analysis"),
        "typesetting" to setOf("documentary", "story", "archive", "explained", "deep dive", "timeline", "analysis"),
        "vinyl pressing" to setOf("documentary", "story", "archive", "explained", "deep dive", "timeline", "analysis"),
        "wire recording" to setOf("documentary", "story", "archive", "explained", "deep dive", "timeline", "analysis"),
        // Animals & Pets: plants/enclosures vs animal care
        "beekeeping" to setOf("behavior", "care", "close up", "documentary", "footage", "rescue"),
        "ant farm" to setOf("behavior", "care", "close up", "documentary", "footage", "feeding"),
        "ant colony" to setOf("behavior", "care", "close up", "documentary", "footage", "feeding"),
        "terrarium" to setOf("care", "close up", "documentary", "footage"),
        "aquascaping" to setOf("care", "close up", "documentary", "footage"),
        "aquarium" to setOf("behavior", "care", "close up", "documentary", "footage", "feeding", "rescue"),
        "reef tank" to setOf("behavior", "care", "close up", "documentary", "footage", "feeding", "rescue"),
        // Books & Words: visual/typographic topics
        "typography" to setOf("review", "analysis", "explanation", "discussion", "history", "behind the scenes", "deep dive"),
        "conlang" to setOf("review", "analysis", "explanation", "discussion", "history", "behind the scenes", "deep dive"),
        "calligraphy practice" to setOf("review", "analysis", "explanation", "discussion", "history", "behind the scenes", "deep dive"),
        // Mind & Puzzles: non-speedrun reasoning
        "optical illusion" to setOf("explained", "tutorial", "challenge", "trick", "breakdown"),
        // Transport: non-road scope
        "air traffic control" to setOf("review", "documentary", "explained", "comparison", "tour"),
        "flight deck" to setOf("review", "documentary", "explained", "walkaround", "tour", "comparison"),
        "railfan" to setOf("documentary", "walkaround", "tour", "explained"),
        // Machines & Workshop: craft topics vs repair/machining
        "leather stamping" to setOf("build", "process", "workshop", "tour", "explained"),
        "tool making" to setOf("build", "process", "workshop", "tour", "explained", "machining"),
        "blacksmith forge" to setOf("build", "process", "workshop", "tour", "explained"),
        "anvil work" to setOf("build", "process", "workshop", "tour", "explained"),
        "spring making" to setOf("build", "process", "workshop", "tour", "explained", "machining"),
        // Culture & Traditions: performances/events vs craft
        "drone show" to setOf("documentary", "explained", "history", "tour", "story", "behind the scenes"),
        "fireworks show" to setOf("documentary", "explained", "history", "ceremony", "tour", "story", "behind the scenes"),
        "parade" to setOf("documentary", "explained", "history", "ceremony", "tour", "story", "behind the scenes"),
        "ballet" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "ballroom" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "flamenco" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "tango" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "morris dancing" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "stilt walking" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "fire dancing" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "aerial silk" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "circus arts" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "acrobatics" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
        "strongman stunts" to setOf("documentary", "explained", "history", "process", "ceremony", "tour", "story", "technique", "behind the scenes"),
    )

    /** Extra per-topic suffix exclusions used where an allowlist is too blunt. */
    private val TOPIC_SUFFIX_DENY: Map<String, Set<String>> = mapOf(
        // Craft & DIY: creation vs restoration
        "joinery" to setOf("restoration", "making"),
        "knife making" to setOf("restoration"),
        "blacksmithing" to setOf("restoration"),
        "resin art" to setOf("restoration"),
        "soap making" to setOf("restoration", "build", "workshop"),
        "candle making" to setOf("restoration", "build", "workshop"),
        "calligraphy" to setOf("build", "restoration"),
        "diy renovation" to setOf("restoration"),
        "origami" to setOf("restoration", "build"),
        "kirigami" to setOf("restoration", "build"),
        "papercraft" to setOf("restoration", "build"),
        "lego builds" to setOf("restoration"),
        "lego technic" to setOf("restoration"),
        "shoe making" to setOf("restoration", "build"),
        "hat making" to setOf("restoration", "build"),
        "instrument building" to setOf("restoration"),
        "guitar building" to setOf("restoration"),
        "synth building" to setOf("restoration"),
        "3d printing" to setOf("restoration"),
        // Food & Cooking: cooking suffix only fits actual cooking topics
        "cooking" to setOf("sourdough"),
        "baking" to setOf("cooking"),
        "sushi" to setOf("cooking"),
        "ramen" to setOf("cooking"),
        "tea ceremony" to setOf("cooking"),
        "latte art" to setOf("street food", "food tour"),
        "coffee roasting" to setOf("street food", "food tour"),
        "coffee brewing" to setOf("street food", "food tour"),
        "ice carving" to setOf("street food", "food tour"),
        "chocolate work" to setOf("cooking"),
        "cake decorating" to setOf("cooking", "street food", "food tour"),
        "sugar sculpture" to setOf("cooking", "street food", "food tour"),
        "cheese making" to setOf("cooking", "plating", "street food"),
        "fermentation" to setOf("cooking", "plating"),
        "pickling" to setOf("cooking", "plating"),
        "home canning" to setOf("cooking", "plating", "street food", "food tour"),
        "molecular gastronomy" to setOf("cooking"),
        "bbq brisket" to setOf("cooking"),
        "dumplings" to setOf("cooking"),
        "fresh pasta" to setOf("cooking"),
        "handmade pasta" to setOf("cooking"),
        "smoking meat" to setOf("cooking"),
        // Science: non-hardware topics
        "physics" to setOf("teardown", "build"),
        "physics demo" to setOf("teardown", "build"),
        "chemistry" to setOf("teardown", "build"),
        "chemistry experiment" to setOf("teardown", "build"),
        "microscope" to setOf("build"),
        "microscopy" to setOf("teardown", "build"),
        "slow motion" to setOf("teardown", "build", "benchmark"),
        "schlieren imaging" to setOf("teardown", "build", "benchmark"),
        "rubens tube" to setOf("benchmark"),
        "acoustic levitation" to setOf("teardown", "benchmark"),
        "ferrofluid" to setOf("teardown", "build", "benchmark"),
        "chladni patterns" to setOf("teardown", "build", "benchmark"),
        "electric arc" to setOf("teardown", "benchmark"),
        "high voltage" to setOf("benchmark"),
        "tesla coil" to setOf("benchmark"),
        "plasma ball" to setOf("build", "benchmark"),
        "liquid nitrogen" to setOf("teardown", "build", "benchmark"),
        "superconductor" to setOf("teardown", "build"),
        "crystal growing" to setOf("teardown", "build", "benchmark"),
        "elephant toothpaste" to setOf("teardown", "build", "benchmark"),
        "biology lab" to setOf("teardown", "build", "benchmark"),
        "dissection" to setOf("teardown", "build", "benchmark"),
        "dna extraction" to setOf("teardown", "build", "benchmark"),
        "geology" to setOf("teardown", "build", "benchmark"),
        "rockhounding" to setOf("teardown", "build", "benchmark"),
        "meteorite" to setOf("build", "benchmark"),
        "neural network" to setOf("slow motion"),
        "machine learning" to setOf("slow motion"),
        "wind energy" to setOf("slow motion"),
        "tidal power" to setOf("slow motion"),
        "desalination" to setOf("slow motion"),
        "water purification" to setOf("slow motion"),
        "satellite tracking" to setOf("launch"),
        "meteor detection" to setOf("tour"),
        "space junk" to setOf("tour", "observation"),
        // Engineering
        "welding" to setOf("restoration"),
        "tig welding" to setOf("restoration", "build"),
        "cnc machining" to setOf("restoration", "build"),
        "lathe work" to setOf("build"),
        "milling machine" to setOf("build"),
        "drone engineering" to setOf("restoration"),
        "robotics" to setOf("restoration"),
        "robot arm" to setOf("restoration"),
        "soldering iron" to setOf("restoration"),
        "wind tunnel" to setOf("build"),
        // Music: acoustic suffix only for acoustic instruments
        "modular synth" to setOf("acoustic"),
        "theremin" to setOf("acoustic"),
        "vinyl dj" to setOf("acoustic"),
        "scratching" to setOf("acoustic"),
        "beat making" to setOf("acoustic"),
        "music production" to setOf("acoustic", "concert"),
        "beatbox" to setOf("acoustic"),
        // Art & Design: speedpaint is digital/timelapse only
        "sculpture" to setOf("speedpaint", "making"),
        "clay sculpting" to setOf("speedpaint"),
        "ceramics" to setOf("speedpaint"),
        "glaze chemistry" to setOf("speedpaint", "making"),
        "glass blowing" to setOf("speedpaint"),
        "stained glass" to setOf("speedpaint"),
        "mosaic art" to setOf("speedpaint", "making"),
        "airbrush" to setOf("speedpaint"),
        "tattoo art" to setOf("speedpaint"),
        "graphic design" to setOf("speedpaint", "making"),
        "poster design" to setOf("speedpaint", "making"),
        "type design" to setOf("speedpaint", "making"),
        // Sports & Movement
        "skateboarding" to setOf("match"),
        "skateboarding tricks" to setOf("match"),
        "snowboarding" to setOf("match"),
        "skiing" to setOf("match"),
        "surfing" to setOf("match"),
        "big wave surfing" to setOf("match"),
        "windsurfing" to setOf("match"),
        "kiteboarding" to setOf("match"),
        "climbing" to setOf("match"),
        "bouldering" to setOf("match"),
        "free solo" to setOf("match"),
        "parkour" to setOf("match"),
        "freerunning" to setOf("match"),
        "gymnastics" to setOf("match"),
        "trampoline" to setOf("match"),
        "tricking" to setOf("match"),
        "breakdancing" to setOf("match"),
        "longboarding" to setOf("match"),
        "street basketball" to setOf("match"),
        "football skills" to setOf("match"),
        "pool tricks" to setOf("match"),
        "juggling" to setOf("match"),
        "slackline" to setOf("match"),
        "highline" to setOf("match"),
        "wingsuit" to setOf("match"),
        "speedcubing" to setOf("match"),
        "chess" to setOf("slow motion", "run", "drills"),
        "go game" to setOf("slow motion", "run", "drills"),
        // Gaming
        "arcade" to setOf("lore"),
        "kerbal space program" to setOf("boss fight"),
        "retro gaming" to setOf("boss fight"),
        // Tech
        "server rack" to setOf("restoration"),
        "e-waste" to setOf("review", "tutorial", "guide"),
        "smart home" to setOf("restoration"),
        "water cooling" to setOf("restoration"),
        // Travel & Places: walking tours only for walking/street places
        "train journey" to setOf("walking tour", "night walk", "street tour", "aerial"),
        "night train" to setOf("walking tour", "night walk", "street tour", "aerial", "food tour"),
        "road trip" to setOf("walking tour", "night walk", "street tour"),
        "van life" to setOf("walking tour", "street tour"),
        "desert drive" to setOf("walking tour", "night walk", "street tour", "food tour"),
        "ice road" to setOf("walking tour", "night walk", "street tour", "food tour"),
        "arctic" to setOf("food tour"),
        "hiking" to setOf("street tour", "food tour", "walking tour", "aerial"),
        "mountain hiking" to setOf("street tour", "food tour", "walking tour", "aerial"),
        "city walk" to setOf("walking tour", "street tour", "aerial"),
        "night walk" to setOf("walking tour", "street tour", "aerial"),
        "tokyo street" to setOf("street tour"),
        "market tour" to setOf("street tour"),
        "night market" to setOf("night walk", "street tour"),
        "abandoned places" to setOf("food tour"),
        "national park" to setOf("street tour"),
        "via ferrata" to setOf("walking tour", "night walk", "street tour", "food tour", "aerial"),
        // Fitness & Health
        "sauna" to setOf("workout", "training", "form breakdown", "mobility", "challenge", "coach", "progression"),
        "cold plunge" to setOf("workout", "training", "form breakdown", "coach"),
        "breathwork" to setOf("workout", "form breakdown", "mobility"),
        "anatomy lesson" to setOf("workout", "training", "form breakdown", "mobility", "challenge", "progression"),
        "medical explainer" to setOf("workout", "training", "form breakdown", "mobility", "challenge", "coach", "progression"),
        "surgery explained" to setOf("workout", "training", "form breakdown", "mobility", "challenge", "coach", "progression", "tips"),
        // Transport
        "aviation" to setOf("test drive"),
        "cargo plane" to setOf("test drive"),
        "fighter jet" to setOf("test drive", "restoration"),
        "helicopter" to setOf("test drive"),
        "hot air balloon" to setOf("test drive"),
        "airship" to setOf("test drive"),
        "train cab" to setOf("test drive"),
        "steam locomotive" to setOf("test drive"),
        "model trains" to setOf("test drive"),
        "trams" to setOf("test drive"),
        "subway" to setOf("test drive"),
        "tall ship" to setOf("test drive"),
        "container ship" to setOf("test drive"),
        "shipyard" to setOf("test drive"),
        "car drift" to setOf("restoration", "teardown"),
        "motorcycle" to setOf("restoration"),
        "rally" to setOf("restoration"),
        "karting" to setOf("restoration"),
        // Animals & Pets
        "chicken coop" to setOf("training"),
        "pigeon racing" to setOf("grooming"),
        "sheep herding" to setOf("grooming"),
        "snake feeding" to setOf("training", "grooming"),
        "reptile enclosure" to setOf("training", "grooming"),
        "falconry" to setOf("grooming"),
        "dressage" to setOf("rescue", "feeding"),
        "cow cuddling" to setOf("training", "rescue"),
        // Comedy
        "stand up comedy" to setOf("hidden camera"),
        "improv comedy" to setOf("hidden camera"),
        "prank" to setOf("stand up"),
        "hidden camera" to setOf("stand up", "improv"),
        // Film & TV
        "film analysis" to setOf("trailer", "behind the scenes", "edit"),
        "cinematography" to setOf("trailer", "review", "commentary"),
        "practical effects" to setOf("trailer"),
        "animatronics" to setOf("trailer", "review"),
        // Home & Garden: gardening suffix is for garden topics only
        "tiny house" to setOf("gardening"),
        "log cabin" to setOf("gardening"),
        "cabin build" to setOf("gardening"),
        "house tour" to setOf("gardening"),
        "room makeover" to setOf("gardening"),
        "homestead" to setOf("restoration"),
        "camping" to setOf("gardening", "restoration", "renovation", "makeover", "before and after", "build"),
        // Food Science
        "food science" to setOf("recipe"),
        "taste test" to setOf("recipe"),
        "blind taste test" to setOf("recipe"),
        "cheese pull" to setOf("recipe"),
        "honey harvest" to setOf("recipe"),
        "salt harvesting" to setOf("recipe"),
        // Culture & Traditions
        "rice harvest" to setOf("craft"),
        "wheat harvest" to setOf("craft"),
        "olive harvest" to setOf("craft"),
        "tea farm" to setOf("ceremony"),
        "coffee farm" to setOf("ceremony"),
        "bread bakery" to setOf("ceremony"),
        "wine making" to setOf("ceremony"),
        "drone show" to setOf("craft", "process", "technique", "ceremony"),
        "fireworks show" to setOf("craft", "process", "technique"),
        // Machines & Workshop
        "guitar pedals" to setOf("machining"),
        // Everyday Physics
        "magnetic" to setOf("build"),
    )

    /** Topics whose domains are close enough to share one coarse category. */
    private val GARDEN_TOPICS: Set<String> = setOf(
        "gardening", "greenhouse", "hydroponics", "bonsai", "kokedama", "composting",
        "permaculture", "permaculture design", "homestead", "lawn care",
    )

    /**
     * Plain `tour` is reserved for travel/place/venue/museum/architecture
     * topics. Culture/performance, craft and personal-care topics (e.g.
     * `sari draping tour`) must never receive it.
     */
    private val TOUR_ALLOWED_TOPICS: Set<String> = setOf(
        // Home & Garden places / architecture
        "interior design", "tiny house", "log cabin", "cabin build", "house tour",
        "room makeover", "camping",
        // Culture & Traditions venues / places
        "tea farm", "coffee farm", "vineyard", "temple stay", "monastery",
        "festival", "street festival", "lantern festival", "carnival",
        // Machines & Workshop venues
        "workshop tour", "blacksmith forge", "foundry",
        // Transport places / vehicle interiors
        "flight deck", "air traffic control", "train cab", "steam locomotive", "railfan",
        "trams", "subway", "tall ship", "container ship", "shipyard",
    )

    private val TEXTILE_RESTORABLE_TOPICS: Set<String> = setOf("sewing machine", "upholstery")

    private val CATEGORY_ALIASES: Map<String, String> = buildMap {
        CATEGORY_SUFFIXES.keys.forEach { category ->
            put(category.lowercase(), category)
            put(category.lowercase().replace("&", "and").replace(WHITESPACE, " "), category)
        }
        mapOf(
            "diy" to "Craft & DIY",
            "craft" to "Craft & DIY",
            "crafts" to "Craft & DIY",
            "crafting" to "Craft & DIY",
            "food" to "Food & Cooking",
            "cooking" to "Food & Cooking",
            "cook" to "Food & Cooking",
            "recipe" to "Food & Cooking",
            "recipes" to "Food & Cooking",
            "baking" to "Food & Cooking",
            "stem" to "Science",
            "physics" to "Science",
            "chemistry" to "Science",
            "biology" to "Science",
            "science & tech" to "Science",
            "nature" to "Nature & Wildlife",
            "wildlife" to "Nature & Wildlife",
            "animals & nature" to "Nature & Wildlife",
            "space" to "Space",
            "aerospace" to "Space",
            "engineering" to "Engineering",
            "electronics" to "Tech",
            "programming" to "Tech",
            "computers" to "Tech",
            "technology" to "Tech",
            "tech & gadgets" to "Tech",
            "gadgets" to "Tech",
            "music" to "Music",
            "art" to "Art & Design",
            "design" to "Art & Design",
            "drawing" to "Art & Design",
            "painting" to "Art & Design",
            "sports" to "Sports & Movement",
            "sport" to "Sports & Movement",
            "movement" to "Sports & Movement",
            "outdoors" to "Sports & Movement",
            "outdoor" to "Sports & Movement",
            "gaming" to "Gaming",
            "games" to "Gaming",
            "game" to "Gaming",
            "video games" to "Gaming",
            "esports" to "Gaming",
            "history" to "History",
            "geography" to "History",
            "archaeology" to "History",
            "travel" to "Travel & Places",
            "places" to "Travel & Places",
            "fitness" to "Fitness & Health",
            "health" to "Fitness & Health",
            "wellness" to "Fitness & Health",
            "transport" to "Transport",
            "transportation" to "Transport",
            "vehicles" to "Transport",
            "aviation" to "Transport",
            "automotive" to "Transport",
            "animals" to "Animals & Pets",
            "pets" to "Animals & Pets",
            "comedy" to "Comedy",
            "humor" to "Comedy",
            "film" to "Film & TV",
            "tv" to "Film & TV",
            "movies" to "Film & TV",
            "movies & tv" to "Film & TV",
            "tv & film" to "Film & TV",
            "cinema" to "Film & TV",
            "books" to "Books & Words",
            "writing" to "Books & Words",
            "literature" to "Books & Words",
            "mind" to "Mind & Puzzles",
            "puzzles" to "Mind & Puzzles",
            "puzzle" to "Mind & Puzzles",
            "home" to "Home & Garden",
            "garden" to "Home & Garden",
            "gardening" to "Home & Garden",
            "water" to "Water & Ocean",
            "ocean" to "Water & Ocean",
            "marine" to "Water & Ocean",
            "extreme" to "Extreme & Stunts",
            "stunts" to "Extreme & Stunts",
            "culture" to "Culture & Traditions",
            "traditions" to "Culture & Traditions",
            "machines" to "Machines & Workshop",
            "workshop" to "Machines & Workshop",
            "tools" to "Machines & Workshop",
            "woodworking" to "Craft & DIY",
            "photography" to "Photography",
            "photo" to "Photography",
            "textiles" to "Textiles & Fiber",
            "fiber" to "Textiles & Fiber",
            "sewing" to "Textiles & Fiber",
            "knitting" to "Textiles & Fiber",
            "food science" to "Food Science",
            "culinary science" to "Food Science",
            "everyday physics" to "Everyday Physics",
            "astronomy" to "Astronomy",
        ).forEach { (raw, canonical) -> put(raw.lowercase(), canonical) }
    }

    private val ALL_SUFFIXES: List<String> = (
        UNIVERSAL_SUFFIXES + CATEGORY_SUFFIXES.values.flatten()
        ).distinct().sortedByDescending { it.length }

    /** Resolves an explicit category/alias; null when truly unknown. */
    fun normalizeCategory(category: String): String? {
        val clean = category.trim().lowercase().replace(WHITESPACE, " ")
        if (clean.isEmpty()) return null
        return CATEGORY_ALIASES[clean]
    }

    /** Resolves category from the explicit label or the known fallback topic bank. */
    fun resolveCategory(category: String, topic: String = ""): String? {
        normalizeCategory(category)?.let { return it }
        val cleanTopic = topic.trim().lowercase().replace(WHITESPACE, " ")
        if (cleanTopic.isEmpty()) return null
        return FallbackQueryPolicy.categoryOfTopic(cleanTopic)
    }

    private val suffixesCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** Category- and sub-topic-guarded suffixes; unknown/open topics get universal suffixes. */
    fun suffixesFor(category: String, topic: String = ""): List<String> {
        val cleanTopic = topic.trim().lowercase().replace(WHITESPACE, " ")
        val cacheKey = category.trim().lowercase() + "|" + cleanTopic
        suffixesCache[cacheKey]?.let { return it }
        val computed = suffixesForUncached(category, cleanTopic)
        if (suffixesCache.size < 4_000) suffixesCache.putIfAbsent(cacheKey, computed)
        return computed
    }

    private fun suffixesForUncached(category: String, key: String): List<String> {
        val canonical = resolveCategory(category, key)
        val base = canonical?.let { CATEGORY_SUFFIXES[it] } ?: UNIVERSAL_SUFFIXES
        if (key.isEmpty()) return base
        var suffixes = base
        TOPIC_SUFFIX_ALLOWLIST[key]?.let { allow ->
            suffixes = suffixes.filter { it in allow }
        }
        TOPIC_SUFFIX_DENY[key]?.let { deny ->
            suffixes = suffixes.filter { it !in deny }
        }
        if (canonical == "Home & Garden" && key !in GARDEN_TOPICS) {
            suffixes = suffixes.filter { it != "gardening" }
        }
        if (canonical == "Textiles & Fiber" && key !in TEXTILE_RESTORABLE_TOPICS) {
            suffixes = suffixes.filter { it != "restoration" }
        }
        // Plain `tour` is a place/venue suffix; never attach it to craft,
        // performance or personal-styling topics such as `sari draping`.
        if (canonical != "Travel & Places" && key !in TOUR_ALLOWED_TOPICS) {
            suffixes = suffixes.filter { it != "tour" }
        }
        return suffixes.ifEmpty { UNIVERSAL_SUFFIXES }
    }

    fun suffixesForCategory(category: String): List<String> =
        CATEGORY_SUFFIXES[category] ?: UNIVERSAL_SUFFIXES

    /** True when [suffix] belongs to the topic's own domain (or universal). */
    fun isSuffixAllowed(category: String, topic: String, suffix: String): Boolean {
        val clean = suffix.trim().lowercase()
        return clean in suffixesFor(category, topic)
    }

    /** Longest weird modifier prefix, or null. */
    private val WEIRD_MODIFIERS_SORTED: List<String> by lazy {
        WEIRD_MODIFIERS.sortedByDescending { it.length }
    }

    fun weirdModifierOf(text: String): String? {
        val lower = text.trim().lowercase()
        return WEIRD_MODIFIERS_SORTED.firstOrNull { lower.startsWith("$it ") }
    }

    /**
     * True when [text] is a weird-modifier prefixed fallback phrase (weird
     * modifier + a known topic or topic + domain suffix). Clean topic seeds
     * that themselves start with a modifier word ("retro gaming", "retro
     * tech", "vintage computing", "cursed objects", "underground tunnels",
     * "miniature worlds", ...) are never treated as weird when the whole
     * query starts with the known clean topic.
     */
    private val weirdCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    fun isWeirdQuery(text: String): Boolean {
        val clean = text.trim().lowercase().replace(WHITESPACE, " ")
        if (clean.isEmpty()) return false
        weirdCache[clean]?.let { return it }
        val computed = isWeirdQueryUncached(clean)
        if (weirdCache.size < MAX_WEIRD_CACHE_ENTRIES) {
            weirdCache.putIfAbsent(clean, computed)
        }
        return computed
    }

    private const val MAX_WEIRD_CACHE_ENTRIES: Int = 24_000

    private fun isWeirdQueryUncached(clean: String): Boolean {
        val modifier = weirdModifierOf(clean) ?: return false
        val fullTopic = FallbackQueryPolicy.longestTopicPrefix(clean)
        if (fullTopic != null && fullTopic.first.startsWith("$modifier ")) return false
        val rest = clean.removePrefix(modifier).trim()
        if (rest.isEmpty()) return false
        return FallbackQueryPolicy.isKnownTopicOrSuffix(rest)
    }

    data class QueryAudit(
        val query: String,
        val topic: String = "",
        val category: String = "",
        val suffix: String = "",
        val weird: Boolean = false,
        val coherent: Boolean = true,
    )

    /**
     * Explains a query for live `FeederDiscovery` logging: matched fallback
     * topic, its category, the suffix and whether the suffix is allowed for
     * that category. Non-fallback/menu queries are reported honestly as open
     * with their known suffix (never falsely flagged as incoherent).
     */
    private val auditCache = java.util.concurrent.ConcurrentHashMap<String, QueryAudit>()

    /** Test/diagnostic helper: number of cached audit results. */
    internal fun auditCacheSize(): Int = auditCache.size

    fun audit(query: String): QueryAudit {
        val clean = query.trim().lowercase().replace(WHITESPACE, " ")
        if (clean.isEmpty()) return QueryAudit(query = query)
        auditCache[clean]?.let { cached ->
            return if (cached.query == query) cached else cached.copy(query = query)
        }
        val computed = auditUncached(query, clean)
        if (auditCache.size < MAX_AUDIT_CACHE_ENTRIES) {
            auditCache.putIfAbsent(clean, computed)
        }
        return computed
    }

    private const val MAX_AUDIT_CACHE_ENTRIES: Int = 24_000

    private fun auditUncached(query: String, clean: String): QueryAudit {
        val modifier = weirdModifierOf(clean)
        val fullTopic = FallbackQueryPolicy.longestTopicPrefix(clean)
        // A clean seed topic that starts with a modifier-like word wins over
        // modifier parsing ("retro gaming", "vintage computing", ...).
        if (fullTopic != null && (modifier == null || fullTopic.first.startsWith("$modifier "))) {
            val topic = fullTopic.first
            val category = fullTopic.second
            val suffix = clean.removePrefix(topic).trim()
            return QueryAudit(
                query = query,
                topic = topic,
                category = category,
                suffix = suffix,
                weird = false,
                coherent = suffix.isEmpty() || isSuffixAllowed(category, topic, suffix),
            )
        }
        if (modifier != null) {
            val base = clean.removePrefix(modifier).trim()
            val matchedTopic = FallbackQueryPolicy.longestTopicPrefix(base)
            if (matchedTopic != null) {
                val topic = matchedTopic.first
                val category = matchedTopic.second
                val suffix = base.removePrefix(topic).trim()
                return QueryAudit(
                    query = query,
                    topic = topic,
                    category = category,
                    suffix = suffix,
                    weird = isWeirdQuery(clean),
                    coherent = suffix.isEmpty() || isSuffixAllowed(category, topic, suffix),
                )
            }
        }
        val suffix = ALL_SUFFIXES.firstOrNull { clean == it || clean.endsWith(" $it") }.orEmpty()
        return QueryAudit(
            query = query,
            topic = "",
            category = "",
            suffix = suffix,
            weird = isWeirdQuery(clean),
            coherent = suffix.isEmpty() || suffix in ALL_SUFFIXES,
        )
    }
}
