package com.example.feeder.discovery

import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Clean, concrete keyword bank for exploration / empty-menu discovery.
 *
 * Phase 1B: a large, balanced, multi-domain pool of hundreds of concrete
 * 1-3 word search phrases across dozens of categories, drawn through a
 * shuffled deck with a rolling cooldown (~80-150 recently used queries
 * persisted) so every open-discovery fetch uses fresh, truly random terms.
 *
 * Every entry is a real, searchable keyword phrase — never filler sentences,
 * era spam, or vague prompts. Pure JVM and deterministic for a given [Random].
 */
object FallbackQueryPolicy {

    private val WHITESPACE = Regex("\\s+")

    /** Persisted rolling cooldown window for recently used queries. */
    const val COOLDOWN_SIZE: Int = 150

    /** Distinct categories in the pool (balanced multi-domain sampling). */
    val CATEGORIES: List<String> = listOf(
        "Craft & DIY", "Food & Cooking", "Science", "Nature & Wildlife",
        "Space", "Engineering", "Music", "Art & Design", "Sports & Movement",
        "Gaming", "Tech", "History", "Travel & Places", "Fitness & Health",
        "Transport", "Animals & Pets", "Comedy", "Film & TV", "Books & Words",
        "Mind & Puzzles", "Home & Garden", "Water & Ocean", "Extreme & Stunts",
        "Culture & Traditions", "Machines & Workshop", "Photography",
        "Textiles & Fiber", "Food Science", "Everyday Physics", "Astronomy",
    )

    private val TOPICS: List<Pair<String, String>> = listOf(
        // Craft & DIY ------------------------------------------------------
        "woodworking" to "Craft & DIY",
        "wood turning" to "Craft & DIY",
        "joinery" to "Craft & DIY",
        "carpentry" to "Craft & DIY",
        "knife making" to "Craft & DIY",
        "blacksmithing" to "Craft & DIY",
        "leather craft" to "Craft & DIY",
        "resin art" to "Craft & DIY",
        "epoxy river table" to "Craft & DIY",
        "soap making" to "Craft & DIY",
        "candle making" to "Craft & DIY",
        "bookbinding" to "Craft & DIY",
        "calligraphy" to "Craft & DIY",
        "origami" to "Craft & DIY",
        "kirigami" to "Craft & DIY",
        "papercraft" to "Craft & DIY",
        "model making" to "Craft & DIY",
        "scale models" to "Craft & DIY",
        "dollhouse miniatures" to "Craft & DIY",
        "gunpla" to "Craft & DIY",
        "lego builds" to "Craft & DIY",
        "lego technic" to "Craft & DIY",
        "3d printing" to "Craft & DIY",
        "3d printing time lapse" to "Craft & DIY",
        "diy renovation" to "Craft & DIY",
        "furniture restoration" to "Craft & DIY",
        "shoe making" to "Craft & DIY",
        "hat making" to "Craft & DIY",
        "instrument building" to "Craft & DIY",
        "guitar building" to "Craft & DIY",
        "synth building" to "Craft & DIY",
        // Food & Cooking ----------------------------------------------------
        "cooking" to "Food & Cooking",
        "baking" to "Food & Cooking",
        "sourdough" to "Food & Cooking",
        "bread making" to "Food & Cooking",
        "pizza making" to "Food & Cooking",
        "street food" to "Food & Cooking",
        "barbecue" to "Food & Cooking",
        "smoking meat" to "Food & Cooking",
        "sushi" to "Food & Cooking",
        "ramen" to "Food & Cooking",
        "knife skills" to "Food & Cooking",
        "chocolate work" to "Food & Cooking",
        "cake decorating" to "Food & Cooking",
        "sugar sculpture" to "Food & Cooking",
        "latte art" to "Food & Cooking",
        "coffee roasting" to "Food & Cooking",
        "coffee brewing" to "Food & Cooking",
        "tea ceremony" to "Food & Cooking",
        "cheese making" to "Food & Cooking",
        "fermentation" to "Food & Cooking",
        "pickling" to "Food & Cooking",
        "home canning" to "Food & Cooking",
        "ice carving" to "Food & Cooking",
        "food styling" to "Food & Cooking",
        "molecular gastronomy" to "Food & Cooking",
        "bbq brisket" to "Food & Cooking",
        "dumplings" to "Food & Cooking",
        "fresh pasta" to "Food & Cooking",
        // Science ------------------------------------------------------------
        "physics" to "Science",
        "physics demo" to "Science",
        "chemistry" to "Science",
        "chemistry experiment" to "Science",
        "microscope" to "Science",
        "microscopy" to "Science",
        "slow motion" to "Science",
        "schlieren imaging" to "Science",
        "rubens tube" to "Science",
        "acoustic levitation" to "Science",
        "ferrofluid" to "Science",
        "chladni patterns" to "Science",
        "electric arc" to "Science",
        "high voltage" to "Science",
        "tesla coil" to "Science",
        "plasma ball" to "Science",
        "liquid nitrogen" to "Science",
        "superconductor" to "Science",
        "crystal growing" to "Science",
        "elephant toothpaste" to "Science",
        "biology lab" to "Science",
        "dissection" to "Science",
        "dna extraction" to "Science",
        "geology" to "Science",
        "rockhounding" to "Science",
        "meteorite" to "Science",
        "seismograph" to "Science",
        // Nature & Wildlife --------------------------------------------------
        "wildlife" to "Nature & Wildlife",
        "bird watching" to "Nature & Wildlife",
        "birdsong" to "Nature & Wildlife",
        "bird flight" to "Nature & Wildlife",
        "hummingbird" to "Nature & Wildlife",
        "owl cam" to "Nature & Wildlife",
        "eagle nest" to "Nature & Wildlife",
        "safari" to "Nature & Wildlife",
        "wildcats" to "Nature & Wildlife",
        "wolf pack" to "Nature & Wildlife",
        "bear cam" to "Nature & Wildlife",
        "whale watching" to "Nature & Wildlife",
        "dolphin pod" to "Nature & Wildlife",
        "octopus" to "Nature & Wildlife",
        "cuttlefish" to "Nature & Wildlife",
        "mantis shrimp" to "Nature & Wildlife",
        "coral reef" to "Nature & Wildlife",
        "bioluminescence" to "Nature & Wildlife",
        "fireflies" to "Nature & Wildlife",
        "timelapse nature" to "Nature & Wildlife",
        "mushroom hunting" to "Nature & Wildlife",
        "mycology" to "Nature & Wildlife",
        "foraging" to "Nature & Wildlife",
        "storm chasing" to "Nature & Wildlife",
        "aurora" to "Nature & Wildlife",
        "volcano" to "Nature & Wildlife",
        "lava flow" to "Nature & Wildlife",
        "cave diving" to "Nature & Wildlife",
        // Space ---------------------------------------------------------------
        "astronomy" to "Space",
        "telescope" to "Space",
        "astrophotography" to "Space",
        "star trails" to "Space",
        "milky way" to "Space",
        "nebula" to "Space",
        "galaxy photos" to "Space",
        "iss tour" to "Space",
        "rocket launch" to "Space",
        "rocket landing" to "Space",
        "spacewalk" to "Space",
        "mars rover" to "Space",
        "jupiter" to "Space",
        "saturn rings" to "Space",
        "solar eclipse" to "Space",
        "lunar eclipse" to "Space",
        "meteor shower" to "Space",
        "satellite tracking" to "Space",
        // Engineering ----------------------------------------------------------
        "engineering" to "Engineering",
        "civil engineering" to "Engineering",
        "bridge construction" to "Engineering",
        "dam engineering" to "Engineering",
        "tunnel boring" to "Engineering",
        "crane operation" to "Engineering",
        "heavy machinery" to "Engineering",
        "excavator" to "Engineering",
        "bulldozer" to "Engineering",
        "concrete pouring" to "Engineering",
        "welding" to "Engineering",
        "tig welding" to "Engineering",
        "cnc machining" to "Engineering",
        "lathe work" to "Engineering",
        "milling machine" to "Engineering",
        "sheet metal" to "Engineering",
        "3d scanning" to "Engineering",
        "drone engineering" to "Engineering",
        "robotics" to "Engineering",
        "robot arm" to "Engineering",
        "quadcopter" to "Engineering",
        "linear motor" to "Engineering",
        "wind tunnel" to "Engineering",
        "reverse engineering" to "Engineering",
        "circuit board" to "Engineering",
        "pcb assembly" to "Engineering",
        "soldering iron" to "Engineering",
        "home lab" to "Engineering",
        // Music ------------------------------------------------------------------
        "guitar" to "Music",
        "guitar solo" to "Music",
        "acoustic cover" to "Music",
        "fingerstyle guitar" to "Music",
        "piano" to "Music",
        "piano improv" to "Music",
        "jazz piano" to "Music",
        "violin" to "Music",
        "cello" to "Music",
        "double bass" to "Music",
        "drumming" to "Music",
        "drum solo" to "Music",
        "marimba" to "Music",
        "steel pan" to "Music",
        "hang drum" to "Music",
        "theremin" to "Music",
        "modular synth" to "Music",
        "beat making" to "Music",
        "music production" to "Music",
        "vinyl dj" to "Music",
        "scratching" to "Music",
        "choir" to "Music",
        "throat singing" to "Music",
        "beatbox" to "Music",
        "live concert" to "Music",
        "street performer" to "Music",
        "busker" to "Music",
        "handpan" to "Music",
        "organ" to "Music",
        "harp" to "Music",
        // Art & Design -------------------------------------------------------------
        "painting" to "Art & Design",
        "oil painting" to "Art & Design",
        "watercolor" to "Art & Design",
        "acrylic pouring" to "Art & Design",
        "digital painting" to "Art & Design",
        "speed paint" to "Art & Design",
        "drawing" to "Art & Design",
        "portrait drawing" to "Art & Design",
        "charcoal drawing" to "Art & Design",
        "ink drawing" to "Art & Design",
        "mural art" to "Art & Design",
        "street art" to "Art & Design",
        "graffiti time lapse" to "Art & Design",
        "sculpture" to "Art & Design",
        "clay sculpting" to "Art & Design",
        "ceramics" to "Art & Design",
        "glaze chemistry" to "Art & Design",
        "glass blowing" to "Art & Design",
        "stained glass" to "Art & Design",
        "mosaic art" to "Art & Design",
        "airbrush" to "Art & Design",
        "tattoo art" to "Art & Design",
        "lettering" to "Art & Design",
        "graphic design" to "Art & Design",
        "poster design" to "Art & Design",
        "type design" to "Art & Design",
        "pixel art" to "Art & Design",
        "voxel art" to "Art & Design",
        // Sports & Movement ----------------------------------------------------------
        "skateboarding" to "Sports & Movement",
        "skateboarding tricks" to "Sports & Movement",
        "snowboarding" to "Sports & Movement",
        "skiing" to "Sports & Movement",
        "surfing" to "Sports & Movement",
        "big wave surfing" to "Sports & Movement",
        "windsurfing" to "Sports & Movement",
        "kiteboarding" to "Sports & Movement",
        "climbing" to "Sports & Movement",
        "bouldering" to "Sports & Movement",
        "free solo" to "Sports & Movement",
        "parkour" to "Sports & Movement",
        "freerunning" to "Sports & Movement",
        "gymnastics" to "Sports & Movement",
        "trampoline" to "Sports & Movement",
        "tricking" to "Sports & Movement",
        "breakdancing" to "Sports & Movement",
        "martial arts" to "Sports & Movement",
        "boxing" to "Sports & Movement",
        "muay thai" to "Sports & Movement",
        "fencing" to "Sports & Movement",
        "archery" to "Sports & Movement",
        "skateboarding" to "Sports & Movement",
        "longboarding" to "Sports & Movement",
        "basketball" to "Sports & Movement",
        "street basketball" to "Sports & Movement",
        "football skills" to "Sports & Movement",
        "pool tricks" to "Sports & Movement",
        "billiards" to "Sports & Movement",
        "darts" to "Sports & Movement",
        "table tennis" to "Sports & Movement",
        "badminton" to "Sports & Movement",
        "bowling" to "Sports & Movement",
        "chess" to "Mind & Puzzles",
        "go game" to "Mind & Puzzles",
        "speedrun" to "Gaming",
        "speedcubing" to "Mind & Puzzles",
        "juggling" to "Sports & Movement",
        "slackline" to "Sports & Movement",
        "highline" to "Sports & Movement",
        "wingsuit" to "Extreme & Stunts",
        // Gaming ----------------------------------------------------------------------
        "retro gaming" to "Gaming",
        "indie games" to "Gaming",
        "game dev" to "Gaming",
        "game design" to "Gaming",
        "speedrun history" to "Gaming",
        "arcade" to "Gaming",
        "pinball" to "Gaming",
        "cosplay" to "Gaming",
        "cosplay armor" to "Gaming",
        "vr gameplay" to "Gaming",
        "flight sim" to "Gaming",
        "racing sim" to "Gaming",
        "kerbal space program" to "Gaming",
        "dwarf fortress" to "Gaming",
        "roguelike" to "Gaming",
        "computer setup" to "Tech",
        // Tech ---------------------------------------------------------------------------
        "programming" to "Tech",
        "live coding" to "Tech",
        "terminal tips" to "Tech",
        "mechanical keyboard" to "Tech",
        "keyboard build" to "Tech",
        "custom pc" to "Tech",
        "pc build" to "Tech",
        "water cooling" to "Tech",
        "server rack" to "Tech",
        "home server" to "Tech",
        "self hosting" to "Tech",
        "network setup" to "Tech",
        "raspberry pi" to "Tech",
        "arduino" to "Tech",
        "esp32" to "Tech",
        "smart home" to "Tech",
        "retro tech" to "Tech",
        "tech restoration" to "Tech",
        "gameboy restore" to "Tech",
        "crt tv" to "Tech",
        "camcorder" to "Tech",
        "e-waste" to "Tech",
        "solar power" to "Tech",
        "battery tech" to "Tech",
        "electric motor" to "Tech",
        // History -------------------------------------------------------------------------
        "history" to "History",
        "ancient rome" to "History",
        "ancient egypt" to "History",
        "medieval combat" to "History",
        "medieval manuscript" to "History",
        "archaeology" to "History",
        "archaeological dig" to "History",
        "paleontology" to "History",
        "fossil prep" to "History",
        "shipwreck" to "History",
        "wwii archive" to "History",
        "restoration archive" to "History",
        "darkroom printing" to "History",
        "printing press" to "History",
        "typesetting" to "History",
        "vinyl pressing" to "History",
        "wire recording" to "History",
        // Travel & Places -------------------------------------------------------------------
        "travel vlog" to "Travel & Places",
        "city walk" to "Travel & Places",
        "night walk" to "Travel & Places",
        "tokyo street" to "Travel & Places",
        "train journey" to "Travel & Places",
        "night train" to "Travel & Places",
        "road trip" to "Travel & Places",
        "van life" to "Travel & Places",
        "camping" to "Home & Garden",
        "hiking" to "Travel & Places",
        "mountain hiking" to "Travel & Places",
        "via ferrata" to "Travel & Places",
        "national park" to "Travel & Places",
        "desert drive" to "Travel & Places",
        "arctic" to "Travel & Places",
        "ice road" to "Travel & Places",
        "market tour" to "Travel & Places",
        "night market" to "Travel & Places",
        "festival" to "Culture & Traditions",
        "street festival" to "Culture & Traditions",
        "lantern festival" to "Culture & Traditions",
        "carnival" to "Culture & Traditions",
        "parade" to "Culture & Traditions",
        "fireworks show" to "Culture & Traditions",
        "drone show" to "Culture & Traditions",
        // Fitness & Health --------------------------------------------------------------
        "fitness routine" to "Fitness & Health",
        "calisthenics" to "Fitness & Health",
        "street workout" to "Fitness & Health",
        "powerlifting" to "Fitness & Health",
        "strongman" to "Fitness & Health",
        "olympic lifting" to "Fitness & Health",
        "mobility" to "Fitness & Health",
        "stretching routine" to "Fitness & Health",
        "yoga flow" to "Fitness & Health",
        "tai chi" to "Fitness & Health",
        "cold plunge" to "Fitness & Health",
        "sauna" to "Fitness & Health",
        "breathwork" to "Fitness & Health",
        "posture" to "Fitness & Health",
        "physiotherapy" to "Fitness & Health",
        "anatomy lesson" to "Fitness & Health",
        "medical explainer" to "Fitness & Health",
        "surgery explained" to "Fitness & Health",
        // Transport ------------------------------------------------------------------------
        "aviation" to "Transport",
        "flight deck" to "Transport",
        "air traffic control" to "Transport",
        "cargo plane" to "Transport",
        "fighter jet" to "Transport",
        "helicopter" to "Transport",
        "hot air balloon" to "Transport",
        "airship" to "Transport",
        "train cab" to "Transport",
        "steam locomotive" to "Transport",
        "model trains" to "Transport",
        "railfan" to "Transport",
        "trams" to "Transport",
        "subway" to "Transport",
        "motorcycle" to "Transport",
        "motorcycle tour" to "Transport",
        "car restoration" to "Transport",
        "engine rebuild" to "Transport",
        "paint correction" to "Transport",
        "car detailing" to "Transport",
        "car drift" to "Transport",
        "rally" to "Transport",
        "formula 1" to "Transport",
        "karting" to "Transport",
        "sailing" to "Water & Ocean",
        "offshore sailing" to "Water & Ocean",
        "tall ship" to "Transport",
        "container ship" to "Transport",
        "shipyard" to "Transport",
        "fishing" to "Water & Ocean",
        "fly fishing" to "Water & Ocean",
        "ice fishing" to "Water & Ocean",
        "spearfishing" to "Water & Ocean",
        "kayaking" to "Water & Ocean",
        "whitewater" to "Water & Ocean",
        "rafting" to "Water & Ocean",
        "freediving" to "Water & Ocean",
        "scuba diving" to "Water & Ocean",
        "surf rescue" to "Water & Ocean",
        "canal boat" to "Water & Ocean",
        // Animals & Pets -------------------------------------------------------------------
        "dog training" to "Animals & Pets",
        "puppy" to "Animals & Pets",
        "cat" to "Animals & Pets",
        "cat behavior" to "Animals & Pets",
        "horse training" to "Animals & Pets",
        "dressage" to "Animals & Pets",
        "farrier" to "Animals & Pets",
        "beekeeping" to "Animals & Pets",
        "ant farm" to "Animals & Pets",
        "ant colony" to "Animals & Pets",
        "terrarium" to "Animals & Pets",
        "aquascaping" to "Animals & Pets",
        "aquarium" to "Animals & Pets",
        "reef tank" to "Animals & Pets",
        "snake feeding" to "Animals & Pets",
        "reptile enclosure" to "Animals & Pets",
        "falconry" to "Animals & Pets",
        "pigeon racing" to "Animals & Pets",
        "chicken coop" to "Animals & Pets",
        "goat farming" to "Animals & Pets",
        "sheep herding" to "Animals & Pets",
        "cow cuddling" to "Animals & Pets",
        // Comedy / Film & TV / Words ---------------------------------------------------------
        "stand up comedy" to "Comedy",
        "improv comedy" to "Comedy",
        "sketch comedy" to "Comedy",
        "prank" to "Comedy",
        "hidden camera" to "Comedy",
        "sitcom clips" to "Film & TV",
        "bts filmmaking" to "Film & TV",
        "film analysis" to "Film & TV",
        "cinematography" to "Film & TV",
        "vfx breakdown" to "Film & TV",
        "practical effects" to "Film & TV",
        "stop motion" to "Film & TV",
        "puppet making" to "Film & TV",
        "animatronics" to "Film & TV",
        "creature design" to "Film & TV",
        "set design" to "Film & TV",
        "documentary" to "Film & TV",
        "short film" to "Film & TV",
        "poetry reading" to "Books & Words",
        "slam poetry" to "Books & Words",
        "typography" to "Books & Words",
        "conlang" to "Books & Words",
        "calligraphy practice" to "Craft & DIY",
        // Mind & Puzzles -----------------------------------------------------------------
        "math" to "Mind & Puzzles",
        "math puzzle" to "Mind & Puzzles",
        "geometry" to "Mind & Puzzles",
        "rubiks cube" to "Mind & Puzzles",
        "lockpicking" to "Mind & Puzzles",
        "escape room" to "Mind & Puzzles",
        "maze" to "Mind & Puzzles",
        "optical illusion" to "Mind & Puzzles",
        "ambigram" to "Mind & Puzzles",
        // Home & Garden -------------------------------------------------------------------
        "gardening" to "Home & Garden",
        "greenhouse" to "Home & Garden",
        "hydroponics" to "Home & Garden",
        "bonsai" to "Home & Garden",
        "kokedama" to "Home & Garden",
        "ikebana" to "Home & Garden",
        "composting" to "Home & Garden",
        "permaculture" to "Home & Garden",
        "homestead" to "Home & Garden",
        "tiny house" to "Home & Garden",
        "log cabin" to "Home & Garden",
        "cabin build" to "Home & Garden",
        "house tour" to "Home & Garden",
        "room makeover" to "Home & Garden",
        "interior design" to "Home & Garden",
        "declutter" to "Home & Garden",
        "cleaning tips" to "Home & Garden",
        "restoration cleaning" to "Home & Garden",
        "carpet cleaning" to "Home & Garden",
        "pressure washing" to "Home & Garden",
        "lawn care" to "Home & Garden",
        // Everyday Physics / Food Science ---------------------------------------------------
        "rube goldberg" to "Everyday Physics",
        "dominoes" to "Everyday Physics",
        "chain reaction" to "Everyday Physics",
        "magnetic" to "Everyday Physics",
        "pendulum" to "Everyday Physics",
        "gyroscope" to "Everyday Physics",
        "vibration" to "Everyday Physics",
        "resonance" to "Everyday Physics",
        "food science" to "Food Science",
        "taste test" to "Food Science",
        "blind taste test" to "Food Science",
        "miso fermentation" to "Food Science",
        "kombucha brew" to "Food Science",
        "cheese pull" to "Food Science",
        "honey harvest" to "Food Science",
        "maple syrup" to "Food Science",
        "salt harvesting" to "Food Science",
        // Photography -----------------------------------------------------------------------
        "photography" to "Photography",
        "film photography" to "Photography",
        "darkroom" to "Photography",
        "large format" to "Photography",
        "anamorphic" to "Photography",
        "drone footage" to "Photography",
        "aerial photography" to "Photography",
        "wildlife photography" to "Photography",
        "street photography" to "Photography",
        "macro photography" to "Photography",
        "product photography" to "Photography",
        "light painting" to "Photography",
        "long exposure" to "Photography",
        "polaroid" to "Photography",
        "photo restoration" to "Photography",
        "color grading" to "Photography",
        // Textiles & Fiber ------------------------------------------------------------------
        "knitting" to "Textiles & Fiber",
        "crochet" to "Textiles & Fiber",
        "crochet pattern" to "Textiles & Fiber",
        "weaving" to "Textiles & Fiber",
        "loom weaving" to "Textiles & Fiber",
        "spinning yarn" to "Textiles & Fiber",
        "natural dye" to "Textiles & Fiber",
        "indigo dye" to "Textiles & Fiber",
        "shibori" to "Textiles & Fiber",
        "batik" to "Textiles & Fiber",
        "quilting" to "Textiles & Fiber",
        "embroidery" to "Textiles & Fiber",
        "sashiko" to "Textiles & Fiber",
        "needle felting" to "Textiles & Fiber",
        "shoemaking" to "Textiles & Fiber",
        "tailoring" to "Textiles & Fiber",
        "sewing machine" to "Textiles & Fiber",
        "upholstery" to "Textiles & Fiber",
        "rug tufting" to "Textiles & Fiber",
        "lace making" to "Textiles & Fiber",
        "harness weaving" to "Textiles & Fiber",
        "fly tying" to "Textiles & Fiber",
        // Culture & Traditions --------------------------------------------------------------
        "tea culture" to "Culture & Traditions",
        "tea farm" to "Culture & Traditions",
        "coffee farm" to "Culture & Traditions",
        "harvest" to "Culture & Traditions",
        "rice harvest" to "Culture & Traditions",
        "wheat harvest" to "Culture & Traditions",
        "olive harvest" to "Culture & Traditions",
        "wine making" to "Culture & Traditions",
        "vineyard" to "Culture & Traditions",
        "bread bakery" to "Culture & Traditions",
        "temple stay" to "Culture & Traditions",
        "monastery" to "Culture & Traditions",
        "calligraphy ink" to "Culture & Traditions",
        "kimono" to "Culture & Traditions",
        "hanbok" to "Culture & Traditions",
        "sari draping" to "Culture & Traditions",
        "pow wow" to "Culture & Traditions",
        "stilt walking" to "Culture & Traditions",
        "morris dancing" to "Culture & Traditions",
        "flamenco" to "Culture & Traditions",
        "tango" to "Culture & Traditions",
        "ballroom" to "Culture & Traditions",
        "ballet" to "Culture & Traditions",
        "circus arts" to "Culture & Traditions",
        "aerial silk" to "Culture & Traditions",
        "fire dancing" to "Culture & Traditions",
        "acrobatics" to "Culture & Traditions",
        "strongman stunts" to "Culture & Traditions",
        // Machines & Workshop ---------------------------------------------------------------
        "workshop tour" to "Machines & Workshop",
        "tool restoration" to "Machines & Workshop",
        "tool making" to "Machines & Workshop",
        "blacksmith forge" to "Machines & Workshop",
        "foundry" to "Machines & Workshop",
        "sand casting" to "Machines & Workshop",
        "metal spinning" to "Machines & Workshop",
        "anvil work" to "Machines & Workshop",
        "leather stamping" to "Machines & Workshop",
        "clock repair" to "Machines & Workshop",
        "watch repair" to "Machines & Workshop",
        "watchmaking" to "Machines & Workshop",
        "typewriter" to "Machines & Workshop",
        "radio repair" to "Machines & Workshop",
        "camera repair" to "Machines & Workshop",
        "lens teardown" to "Machines & Workshop",
        "projector" to "Machines & Workshop",
        "jukebox" to "Machines & Workshop",
        "pinball restore" to "Machines & Workshop",
        "engine lathe" to "Machines & Workshop",
        "gear cutting" to "Machines & Workshop",
        "spring making" to "Machines & Workshop",
        // Astronomy (extra) ------------------------------------------------------------------
        "star party" to "Astronomy",
        "meteor detection" to "Astronomy",
        "space junk" to "Astronomy",
        "planetarium" to "Astronomy",
        "space history" to "Astronomy",
        // Extreme & Stunts -------------------------------------------------------------------
        "base jump" to "Extreme & Stunts",
        "skydiving" to "Extreme & Stunts",
        "indoor skydiving" to "Extreme & Stunts",
        "hang gliding" to "Extreme & Stunts",
        "paragliding" to "Extreme & Stunts",
        "cliff diving" to "Extreme & Stunts",
        "cave diving" to "Extreme & Stunts",
        "ice climbing" to "Extreme & Stunts",
        "mountaineering" to "Extreme & Stunts",
        "everest" to "Extreme & Stunts",
        "k2" to "Extreme & Stunts",
        "fatbike" to "Extreme & Stunts",
        "sandboarding" to "Extreme & Stunts",
        "skimboard" to "Extreme & Stunts",
        "flowrider" to "Extreme & Stunts",
        "zorb" to "Extreme & Stunts",
        "fire dancing" to "Extreme & Stunts",
        "blacksmithing" to "Machines & Workshop",
        "guitar pedals" to "Machines & Workshop",
        "handmade pasta" to "Food & Cooking",
        "neural network" to "Science",
        "machine learning" to "Science",
        "wind energy" to "Science",
        "tidal power" to "Science",
        "desalination" to "Science",
        "water purification" to "Science",
        "permaculture design" to "Home & Garden",
        // Oddball / niche topic seeds for weird-but-coherent combos.
        "medieval history" to "History",
        "deep sea" to "Nature & Wildlife",
        "abandoned places" to "Travel & Places",
        "lost media" to "Film & TV",
        "vintage computing" to "Tech",
        "underground tunnels" to "Engineering",
        "miniature worlds" to "Craft & DIY",
        "cursed objects" to "Culture & Traditions",
    )

    private val SHORT_SUFFIXES = listOf("shorts", "clips", "highlights", "edit")
    private val LONG_SUFFIXES = listOf("documentary", "tutorial", "gameplay", "guide")

    /** Target share of weird/unexpected phrases in the generated fallback pool. */
    const val WEIRD_SHARE: Double = 0.20

    /** Curated weird-but-coherent examples guaranteed to be in the pool. */
    private val CURATED_WEIRD_PHRASES = listOf(
        "obscure medieval history documentary",
        "cursed soldering iron build",
        "forgotten arcade speedrun",
        "bizarre deep sea footage",
        "unexplained deep sea sounds",
        "liminal abandoned places walking tour",
        "forgotten lost media analysis",
        "weird vintage computing teardown",
        "absurd miniature worlds timelapse",
        "secret underground tunnels documentary",
    )

    /** Clean, deduped topic list (query, category). */
    val TOPIC_POOL: List<Pair<String, String>> = TOPICS
        .map { (topic, category) -> topic.trim() to category.trim() }
        .filter { (topic, category) ->
            topic.isNotEmpty() && category.isNotEmpty() &&
                topic.none { it == '_' } &&
                !topic.contains("animation", ignoreCase = true) &&
                !topic.contains("pottery", ignoreCase = true)
        }
        .distinctBy { it.first.lowercase() }

    private val TOPIC_INDEX: Map<String, String> by lazy {
        TOPIC_POOL.associate { (topic, category) -> topic.lowercase() to category }
    }

    private val TOPIC_ENTRIES_BY_LENGTH: List<Pair<String, String>> by lazy {
        TOPIC_POOL
            .map { (topic, category) -> topic.lowercase() to category }
            .sortedByDescending { it.first.length }
    }

    private val TOPIC_ENTRIES_BY_FIRST_WORD: Map<String, List<Pair<String, String>>> by lazy {
        TOPIC_ENTRIES_BY_LENGTH.groupBy { it.first.substringBefore(' ') }
    }

    /** Category of a known fallback topic, or null for open/user topics. */
    fun categoryOfTopic(topic: String): String? =
        TOPIC_INDEX[com.example.feeder.graph.EntityTextPolicy.collapseWhitespace(topic.trim().lowercase())]

    /** Longest known fallback topic that prefixes [lowerQuery], with category. */
    fun longestTopicPrefix(lowerQuery: String): Pair<String, String>? {
        val clean = lowerQuery.trim().lowercase()
        if (clean.isEmpty()) return null
        val firstWord = clean.substringBefore(' ')
        val candidates = TOPIC_ENTRIES_BY_FIRST_WORD[firstWord] ?: return null
        for ((topic, category) in candidates) {
            if (clean == topic || clean.startsWith("$topic ")) {
                return topic to category
            }
        }
        return null
    }

    /** True when [text] starts with a known topic (bare topic + optional suffix). */
    fun isKnownTopicOrSuffix(text: String): Boolean =
        longestTopicPrefix(text) != null

    private fun orderedSuffixes(category: String, topic: String, formatMix: Double): List<String> {
        val suffixes = TopicSuffixPolicy.suffixesFor(category, topic)
        fun wordCount(value: String) = value.split(' ').count { it.isNotBlank() }
        return when {
            formatMix >= 0.6 -> suffixes.sortedByDescending { wordCount(it) }
            formatMix <= 0.4 -> suffixes.sortedBy { wordCount(it) }
            else -> suffixes
        }
    }

    /**
     * Deterministic multi-domain expanded pool: bare concrete topics, only
     * category-matched 2-3 word suffix variants, and a controlled ~20% blend
     * of weird/unexpected modifiers (still attached to coherent topics/suffixes).
     * Several thousand distinct phrases so a shuffled-deck exhaustion cycle can
     * run without repeating any term.
     */
    private val expandedPoolCache =
        java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** Cache key includes only inputs that can change the generated pool. */
    private fun expandedPoolKey(format: Double, popularity: Double): String =
        String.format(
            java.util.Locale.US,
            "f=%.4f|p=%.4f",
            format,
            if (popularity.isFinite()) popularity.coerceIn(0.0, 1.0) else 0.5,
        )

    /** Drops generated expanded pools on memory pressure (rebuilt on demand). */
    fun clearExpandedCache() {
        expandedPoolCache.clear()
    }

    /** Test/diagnostic helper: number of distinct cached expanded pools. */
    internal fun expandedPoolCacheSize(): Int = expandedPoolCache.size

    fun expandedPool(
        formatMix: Double = 0.5,
        popularityMix: Double = 0.5,
        tombstones: MenuTopicTombstones = MenuTopicTombstones.EMPTY,
    ): List<String> {
        val format = if (formatMix.isFinite()) formatMix.coerceIn(0.0, 1.0) else 0.5
        val popularity = if (popularityMix.isFinite()) popularityMix.coerceIn(0.0, 1.0) else 0.5
        val key = expandedPoolKey(format, popularity)
        val cached = expandedPoolCache[key] ?: run {
            val built = buildExpandedPool(format)
            expandedPoolCache.putIfAbsent(key, built) ?: built
        }
        if (tombstones.isEmpty) return cached
        return cached.filterNot { tombstones.matchesQuery(it) }
    }

    /**
     * Cheap bounded fallback list for graph shortfalls (typically 1-5 slots):
     * never builds the multi-thousand expanded pool. Deterministic for [random].
     */
    fun compactPool(
        formatMix: Double,
        random: Random,
        limit: Int = 64,
        tombstones: MenuTopicTombstones = MenuTopicTombstones.EMPTY,
    ): List<String> {
        if (limit <= 0) return emptyList()
        val format = if (formatMix.isFinite()) formatMix.coerceIn(0.0, 1.0) else 0.5
        val out = LinkedHashSet<String>()
        val topics = TOPIC_POOL.shuffled(random)
        for ((topic, category) in topics) {
            if (out.size >= limit) break
            val clean = normalize(topic)
            if (QueryMixPolicy.isRealQuery(clean) && (tombstones.isEmpty || !tombstones.matchesQuery(clean))) {
                out += clean
            }
            if (out.size >= limit) break
            val words = clean.split(' ').count { it.isNotBlank() }
            if (words <= 2) {
                val suffix = orderedSuffixes(category, topic, format).firstOrNull() ?: continue
                if (clean.contains(suffix, ignoreCase = true)) continue
                val phrase = normalize("$clean $suffix")
                if (QueryMixPolicy.isRealQuery(phrase) &&
                    (tombstones.isEmpty || !tombstones.matchesQuery(phrase))
                ) {
                    out += phrase
                }
            }
        }
        return out.toList()
    }

    private fun buildExpandedPool(format: Double): List<String> {
        val base = LinkedHashSet<String>()
        for ((topic, category) in TOPIC_POOL) {
            val cleanTopic = normalize(topic)
            if (QueryMixPolicy.isRealQuery(cleanTopic)) base += cleanTopic
            val words = cleanTopic.split(' ').count { it.isNotBlank() }
            if (words <= 2) {
                for (suffix in orderedSuffixes(category, topic, format)) {
                    if (cleanTopic.contains(suffix, ignoreCase = true)) continue
                    val phrase = normalize("$cleanTopic $suffix")
                    if (QueryMixPolicy.isRealQuery(phrase)) base += phrase
                }
            }
        }

        val modifiers = TopicSuffixPolicy.WEIRD_MODIFIERS
        val weirdCandidates = LinkedHashSet<String>()
        for (variant in 0 until 3) {
            for ((index, pair) in TOPIC_POOL.withIndex()) {
                val (topic, category) = pair
                val cleanTopic = normalize(topic)
                val modifier = modifiers[(index + variant * 5) % modifiers.size]
                if (cleanTopic.startsWith("$modifier ")) continue
                val suffixes = orderedSuffixes(category, topic, format)
                    .filterNot { cleanTopic.contains(it, ignoreCase = true) }
                val suffix = when (variant) {
                    0 -> null
                    1 -> suffixes.getOrNull(0)
                    else -> suffixes.getOrNull(1) ?: suffixes.getOrNull(0)
                }
                val raw = if (suffix == null) {
                    "$modifier $cleanTopic"
                } else {
                    "$modifier $cleanTopic $suffix"
                }
                val phrase = normalize(raw)
                if (phrase.lowercase() in base) continue
                if (!QueryMixPolicy.isRealQuery(phrase)) continue
                weirdCandidates += phrase
            }
        }

        val curated = CURATED_WEIRD_PHRASES
            .map { normalize(it) }
            .filter { QueryMixPolicy.isRealQuery(it) && it.lowercase() !in base }
        val share = WEIRD_SHARE.coerceIn(0.0, 0.49)
        val desiredWeird = if (share <= 0.0) 0 else {
            (base.size * share / (1.0 - share)).toInt().coerceAtLeast(curated.size)
        }
        val selected = LinkedHashSet<String>()
        selected += curated
        val remaining = (desiredWeird - selected.size).coerceAtLeast(0)
        if (remaining > 0) {
            val available = weirdCandidates.filterNot { it in selected }
            if (available.isNotEmpty()) {
                val count = remaining.coerceAtMost(available.size)
                if (count >= available.size) {
                    selected += available
                } else {
                    val step = available.size.toDouble() / count.toDouble()
                    for (i in 0 until count) {
                        val pick = (i * step).toInt().coerceIn(0, available.lastIndex)
                        selected += available[pick]
                    }
                }
            }
        }
        val out = LinkedHashSet<String>(base)
        out += selected
        return out.toList()
    }

    /**
     * Shuffled free-query pool. When [recent] is non-empty those queries are
     * excluded first (rolling cooldown); if the whole pool is cooling down the
     * exclusion is relaxed so discovery can never starve. Pure JVM and
     * deterministic for a supplied [random].
     */
    fun pool(
        formatMix: Double,
        random: Random,
        popularityMix: Double = 0.5,
        recent: Collection<String> = emptyList(),
        tombstones: MenuTopicTombstones = MenuTopicTombstones.EMPTY,
    ): List<String> {
        val base = expandedPool(formatMix, popularityMix, tombstones)
        val blocked = recent.map { normalize(it).lowercase() }.filter { it.isNotEmpty() }.toSet()
        val fresh = if (blocked.isEmpty()) base else base.filter { it.lowercase() !in blocked }
        return fresh.shuffled(random)
    }

    /**
     * Stratified draw for one mix: keeps the requested weird share inside the
     * 15-25% band instead of leaving it to hypergeometric luck on a shuffled
     * pool. Order remains randomized and recent/cooldown filtering is applied
     * by the caller before this selection.
     */
    fun mixedSelection(
        pool: List<String>,
        count: Int,
        random: Random = Random.Default,
        weirdShare: Double = WEIRD_SHARE,
        /** Reddit hot-path opt-in: avoid shuffling the full multi-thousand pool. */
        fastSample: Boolean = false,
    ): List<String> {
        if (count <= 0 || pool.isEmpty()) return emptyList()
        if (!fastSample) {
            val unique = pool.distinctBy { it.trim().lowercase() }
            if (unique.size <= count) return unique.shuffled(random)
            val weird = unique.filter { TopicSuffixPolicy.isSelectionWeirdQuery(it) }.shuffled(random)
            val clean = unique.filterNot { TopicSuffixPolicy.isSelectionWeirdQuery(it) }.shuffled(random)
            val share = if (weirdShare.isFinite()) weirdShare.coerceIn(0.0, 0.45) else WEIRD_SHARE
            val desiredWeird = (count * share).roundToInt().coerceIn(0, count)
            val pickedWeird = ArrayList<String>(desiredWeird)
            val pickedClean = ArrayList<String>(count - desiredWeird)
            for (item in weird) {
                if (pickedWeird.size >= desiredWeird) break
                pickedWeird += item
            }
            val remaining = count - pickedWeird.size
            for (item in clean) {
                if (pickedClean.size >= remaining) break
                pickedClean += item
            }
            if (pickedWeird.size + pickedClean.size < count) {
                val used = HashSet<String>(pickedWeird.size + pickedClean.size)
                for (item in pickedWeird) used += item.trim().lowercase()
                for (item in pickedClean) used += item.trim().lowercase()
                val leftovers = unique.filter { it.trim().lowercase() !in used }
                val need = count - pickedWeird.size - pickedClean.size
                for (item in leftovers.take(need)) {
                    if (TopicSuffixPolicy.isSelectionWeirdQuery(item)) pickedWeird += item else pickedClean += item
                }
            }
            val out = ArrayList<String>(pickedWeird.size + pickedClean.size)
            out += pickedWeird
            out += pickedClean
            return out.shuffled(random)
        }
        val unique = if (pool.size <= 1) pool else pool.distinctBy { it.trim().lowercase() }
        if (unique.size <= count) return unique.shuffled(random)
        val weird = unique.filter { TopicSuffixPolicy.isSelectionWeirdQuery(it) }
        val clean = unique.filterNot { TopicSuffixPolicy.isSelectionWeirdQuery(it) }
        val share = if (weirdShare.isFinite()) weirdShare.coerceIn(0.0, 0.45) else WEIRD_SHARE
        val desiredWeird = (count * share).roundToInt().coerceIn(0, count)
        val pickedWeird = sampleDistinct(weird, desiredWeird, random)
        val remaining = count - pickedWeird.size
        val pickedClean = sampleDistinct(clean, remaining, random)
        if (pickedWeird.size + pickedClean.size < count) {
            val used = HashSet<String>(pickedWeird.size + pickedClean.size)
            for (item in pickedWeird) used += item.trim().lowercase()
            for (item in pickedClean) used += item.trim().lowercase()
            val need = count - pickedWeird.size - pickedClean.size
            var added = 0
            for (item in unique) {
                if (added >= need) break
                if (item.trim().lowercase() in used) continue
                if (TopicSuffixPolicy.isSelectionWeirdQuery(item)) pickedWeird += item else pickedClean += item
                added++
            }
        }
        val out = ArrayList<String>(pickedWeird.size + pickedClean.size)
        out += pickedWeird
        out += pickedClean
        return out.shuffled(random)
    }

    /**
     * Fast path for cached/pre-split pools (Reddit hot path): caller already
     * knows weird/clean membership and uniqueness, so no full-pool scan runs.
     */
    fun mixedSelectionPrepared(
        weirdPool: List<String>,
        cleanPool: List<String>,
        count: Int,
        random: Random = Random.Default,
        weirdShare: Double = WEIRD_SHARE,
    ): List<String> {
        if (count <= 0 || (weirdPool.isEmpty() && cleanPool.isEmpty())) return emptyList()
        val share = if (weirdShare.isFinite()) weirdShare.coerceIn(0.0, 0.45) else WEIRD_SHARE
        val desiredWeird = (count * share).roundToInt().coerceIn(0, count)
        val pickedWeird = sampleDistinct(weirdPool, desiredWeird, random)
        val pickedClean = sampleDistinct(cleanPool, count - pickedWeird.size, random)
        if (pickedWeird.size + pickedClean.size < count) {
            val used = HashSet<String>(pickedWeird.size + pickedClean.size)
            for (item in pickedWeird) used += item.trim().lowercase()
            for (item in pickedClean) used += item.trim().lowercase()
            var need = count - pickedWeird.size - pickedClean.size
            for (item in weirdPool) {
                if (need <= 0) break
                if (item.trim().lowercase() in used) continue
                pickedWeird += item
                used += item.trim().lowercase()
                need--
            }
            for (item in cleanPool) {
                if (need <= 0) break
                if (item.trim().lowercase() in used) continue
                pickedClean += item
                used += item.trim().lowercase()
                need--
            }
        }
        val out = ArrayList<String>(pickedWeird.size + pickedClean.size)
        out += pickedWeird
        out += pickedClean
        return out.shuffled(random)
    }

    /** Uniform index sample without shuffling/copying the full pool. */
    private fun sampleDistinct(
        items: List<String>,
        count: Int,
        random: Random,
    ): ArrayList<String> {
        val wanted = count.coerceAtMost(items.size).coerceAtLeast(0)
        val out = ArrayList<String>(wanted)
        if (wanted <= 0 || items.isEmpty()) return out
        if (wanted >= items.size) {
            out += items
            out.shuffle(random)
            return out
        }
        val picked = HashSet<Int>(wanted * 2 + 1)
        while (out.size < wanted) {
            val index = random.nextInt(items.size)
            if (picked.add(index)) out += items[index]
        }
        return out
    }

    private fun normalize(text: String): String =
        text.replace(WHITESPACE, " ")
            .trim()
            .take(QueryMixPolicy.MAX_QUERY_CHARS)
            .trim()

    /**
     * Balanced category coverage: how many distinct categories to include in
     * one draw, so a batch never collapses into a single domain.
     */
    fun categoryQuota(batchSize: Int): Int =
        (batchSize.coerceAtMost(CATEGORIES.size)).coerceAtLeast(1)
}
