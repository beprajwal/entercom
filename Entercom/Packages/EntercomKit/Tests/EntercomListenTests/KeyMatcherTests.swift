import EntercomLoop
import Testing
@testable import EntercomListen

private let ride = KeyMatcher(labels: LoopTemplate.ride.keys.map(\.label))
private let trek = KeyMatcher(labels: LoopTemplate.trek.keys.map(\.label))
private let home = KeyMatcher(labels: LoopTemplate.home.keys.map(\.label))

struct KeyMatcherTests {
    @Test func normalisation() {
        #expect(KeyMatcher.normalize("  WHICH  way?! ") == "which way")
        #expect(KeyMatcher.normalize("It’s all good.") == "its all good")
        #expect(KeyMatcher.normalize("...") == "")
    }

    @Test func exactLabelsAndCase() {
        for label in LoopTemplate.ride.keys.map(\.label) {
            #expect(ride.match(label.lowercased()) == label)
        }
        #expect(ride.match("Hazard!") == "HAZARD")
        #expect(ride.match("stopped") == "STOPPING")
        #expect(ride.match("re group") == "REGROUP")
        #expect(ride.match("hazards") == "HAZARD")
    }

    @Test(arguments: [
        ("hajjad", "HAZARD"), ("ajarred", "HAZARD"),
        ("write", "RIGHT"), ("rite", "RIGHT"),
        ("lift", "LEFT"),
        ("regrew", "REGROUP"),
    ])
    func spikeMishearings(heard: String, label: String) {
        #expect(ride.match(heard) == label)
        #expect(ride.matchCommand(heard) == label)
    }

    @Test func multiWordLabels() {
        #expect(trek.match("which way") == "WHICH WAY?")
        #expect(trek.match("Which way?") == "WHICH WAY?")
        #expect(trek.match("wait up") == "WAIT UP")
        #expect(trek.match("waitup") == "WAIT UP")
        #expect(trek.match("weight up") == "WAIT UP")     // sound-alike
        #expect(trek.match("all good") == "ALL GOOD")
        #expect(home.match("on my way") == "ON MY WAY")
        #expect(home.match("on my weigh") == "ON MY WAY")
        #expect(home.match("onmyway") == "ON MY WAY")
        #expect(home.match("call me") == "CALL ME")
        #expect(home.match("come here") == "COME HERE")
    }

    @Test func customLabels() {
        let m = KeyMatcher(labels: ["COFFEE", "FLAT TYRE", "SLOW DOWN", "GO", "MEET AT TOP", "PHOTO"])
        #expect(m.match("flat tyre") == "FLAT TYRE")
        #expect(m.match("photo") == "PHOTO")
        #expect(m.match("fotoh") == "PHOTO")
        #expect(m.match("slow down please") == "SLOW DOWN")
        #expect(m.match("the weather is lovely") == nil)
        // Duplicates / blanks are ignored.
        #expect(KeyMatcher(labels: ["GO", "go", " "]).labels == ["GO"])
    }

    @Test(arguments: [
        "the weather is lovely today",
        "I think we should have lunch soon",
        "can you hear me",
        "",
        "um",
    ])
    func freeSpeechIsNil(text: String) {
        for m in [ride, trek, home] {
            #expect(m.matchCommand(text) == nil, "\(m.labels)")
        }
    }

    @Test(arguments: [
        "I think we should have lunch soon",
        "can you hear me",
        "nice view from up there",
    ])
    func freeSpeechWithoutSoundAlikesIsNilEvenForMatch(text: String) {
        for m in [ride, trek, home] {
            #expect(m.match(text) == nil, "\(m.labels)")
        }
    }

    @Test func soundAlikesInsideLongSpeechOnlyHitLooseMatch() {
        // "weather" sounds like WATER: fine for `match`, but a command
        // window (matchCommand) keeps the sentence as a clip.
        #expect(trek.match("the weather is lovely today") == "WATER")
        #expect(trek.matchCommand("the weather is lovely today") == nil)
    }

    @Test func commandRejectsSpeechThatMerelyContainsALabel() {
        #expect(ride.match("there's a hazard on the left side of the road") == "HAZARD")
        #expect(ride.matchCommand("there's a hazard on the left side of the road") == nil)
        #expect(ride.matchCommand("uh hazard") == "HAZARD")
        #expect(ride.matchCommand("hazard hazard") == "HAZARD")
        #expect(trek.matchCommand("which way now") == "WHICH WAY?")
        #expect(ride.matchCommand("turn left at the lights") == nil)
    }

    @Test func exactUtteranceOnly() {
        #expect(ride.exactUtterance("Hazard.") == "HAZARD")
        #expect(ride.exactUtterance("uh hazard") == nil)
        #expect(trek.exactUtterance("which way") == "WHICH WAY?")
    }

    @Test func ambiguousSoundAlikeReturnsNil() {
        // Halfway between two labels: no guess.
        let m = KeyMatcher(labels: ["BATS", "CATS", "X", "Y", "Z", "W"])
        #expect(KeyMatcher.similarity(KeyMatcher.skeleton("pats"), KeyMatcher.skeleton("bats")) >= KeyMatcher.minSimilarity)
        #expect(m.match("pats") == nil)
        #expect(m.match("bats") == "BATS")
    }

    /// Every built-in template's labels are far enough apart that each one,
    /// said cleanly, matches itself and no two labels sound alike.
    @Test func builtInTemplatesHaveNoAmbiguousPairs() {
        #expect(LoopTemplate.builtIns.count >= 3)
        for template in LoopTemplate.builtIns {
            let labels = template.keys.map(\.label)
            let matcher = KeyMatcher(labels: labels)
            #expect(matcher.labels.count == labels.count)
            for label in labels {
                #expect(matcher.match(label) == label)
                #expect(matcher.matchCommand(label) == label)
            }
            for (i, a) in labels.enumerated() {
                for b in labels[(i + 1)...] {
                    let sa = KeyMatcher.skeleton(KeyMatcher.normalize(a).replacingOccurrences(of: " ", with: ""))
                    let sb = KeyMatcher.skeleton(KeyMatcher.normalize(b).replacingOccurrences(of: " ", with: ""))
                    let sim = KeyMatcher.similarity(sa, sb)
                    // Ambiguous = a label said perfectly (similarity 1 to
                    // itself) couldn't clear the margin over another label.
                    // Closest pair today: TREK WAIT UP ~ WATER at 0.8.
                    #expect(sim < 1 - KeyMatcher.minMargin, "\(template.id): \(a) ~ \(b) (\(sim))")
                }
            }
        }
    }

    @Test func closestBuiltInPairStillSeparates() {
        #expect(trek.match("watter") == "WATER")
        #expect(trek.match("wader") == "WATER")
        #expect(trek.match("weight up") == "WAIT UP")
        #expect(trek.match("wotta") == nil) // halfway between the two: no guess
    }

    @Test func skeletonAndSimilarity() {
        #expect(KeyMatcher.skeleton("hazard") == "asard")
        #expect(KeyMatcher.skeleton("write") == KeyMatcher.skeleton("right"))
        #expect(KeyMatcher.skeleton("lift") == KeyMatcher.skeleton("left"))
        #expect(KeyMatcher.similarity("", "") == 1)
        #expect(KeyMatcher.similarity("abc", "") == 0)
        #expect(KeyMatcher.similarity("abcd", "abcf") == 0.75)
    }
}
