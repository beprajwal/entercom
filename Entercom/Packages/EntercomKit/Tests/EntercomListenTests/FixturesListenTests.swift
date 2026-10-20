import FixtureKit
import Foundation
import Testing
import EntercomLoop
import EntercomVoice
@testable import EntercomListen

/// Outputs are evaluated by Swift production logic, never hand-authored expected Android values.
@Suite @MainActor struct FixturesListenTests {
    private func nullable<T>(_ value: T?) -> Any { value.map { $0 as Any } ?? NSNull() }
    private func segment(_ value: TranscriptSegment) -> [String: Any] {
        ["text": value.text, "start": value.start, "end": value.end, "final": value.isFinal,
         "words": value.words.map { ["text": $0.text, "start": $0.start, "end": $0.end] as [String: Any] }]
    }
    private func readSegment(_ d: [String: Any]) -> TranscriptSegment {
        TranscriptSegment(text: d["text"] as! String, start: d["start"] as! Double,
            end: d["end"] as! Double, isFinal: d["final"] as! Bool,
            words: (d["words"] as! [[String: Any]]).map {
                .init($0["text"] as! String, start: $0["start"] as! Double, end: $0["end"] as! Double)
            })
    }
    private func outcome(_ o: CommandWindow.Outcome?) -> Any {
        guard let o else { return NSNull() }
        switch o {
        case .preset(let label): return ["kind": "preset", "label": label]
        case .speech: return ["kind": "speech"]
        case .silence: return ["kind": "silence"]
        }
    }
    private func ingest(_ text: String, _ start: Double, _ end: Double, _ now: Double,
                        final: Bool = false, timed: Bool = true) -> [String: Any] {
        ["op": "ingest", "now": now, "segment": segment(timed
            ? .timed(text, start: start, end: end, isFinal: final)
            : TranscriptSegment(text: text, start: start, end: end, isFinal: final))]
    }
    @Test func listen() throws {
        var cases: [[String: Any]] = []
        let ride = LoopTemplate.ride.keys.map(\.label)
        let trek = LoopTemplate.trek.keys.map(\.label)
        let home = LoopTemplate.home.keys.map(\.label)
        let custom = ["COFFEE", "FLAT TYRE", "SLOW DOWN", "GO", "MEET AT TOP", "PHOTO"]
        let groups: [(String, [String], [String])] = [
            ("ride", ride, ride + ["Hazard!", "stopped", "re group", "hazards", "hajjad", "ajarred", "write", "rite", "lift", "regrew", "there's a hazard on the left side of the road", "uh hazard", "hazard hazard", "turn left at the lights", "Hazard."]),
            ("trek", trek, trek + ["which way", "Which way?", "waitup", "weight up", "all good", "the weather is lovely today", "which way now", "watter", "wader", "wotta"]),
            ("home", home, home + ["on my weigh", "onmyway", "call me", "come here", "omw", "come over here"]),
            ("custom", custom, ["flat tyre", "photo", "fotoh", "slow down please", "the weather is lovely"]),
            ("duplicates", ["GO", "go", " "], ["go", "GO!"]),
            ("ambiguity", ["BATS", "CATS", "X", "Y", "Z", "W"], ["pats", "bats"]),
            ("canonical-composed-label", ["CAFÉ"], ["CAFE\u{301}"]),
            ("canonical-decomposed-label", ["CAFE\u{301}"], ["CAFÉ"]),
            ("unicode", ["DÉJÀ", "𐐀", "CAFE\u{301}"], ["Déjà!", "𐐀", "CAFE\u{301}", "It’s all good.", "  WHICH  way?! ", "...", "１２"]),
        ]
        let free = ["the weather is lovely today", "I think we should have lunch soon", "can you hear me", "", "um", "nice view from up there"]
        for (id, labels, inputs) in groups {
            let matcher = KeyMatcher(labels: labels)
            for (index, text) in (inputs + free).enumerated() {
                cases.append(["kind": "matcher", "id": "\(id)-\(index)", "labels": labels, "text": text,
                    "expect": ["labels": matcher.labels, "normalized": KeyMatcher.normalize(text), "skeleton": KeyMatcher.skeleton(text),
                        "loose": nullable(matcher.match(text)), "command": nullable(matcher.matchCommand(text)), "exact": nullable(matcher.exactUtterance(text))]])
            }
        }
        cases.append(["kind":"similarity","id":"canonical-equivalence","a":"é","b":"e\u{301}","expect":KeyMatcher.similarity("é","e\u{301}")])
        let button = CommandWindow.Boundary(audioStart: 3)
        let wake = CommandWindow.Boundary(audioStart: 1.6, wakeSegmentStart: 1, wordsThroughWake: 1)
        let tick: (Double) -> [String: Any] = { ["op": "tick", "now": $0] }
        var hardEvents: [[String: Any]] = []
        var words: [String] = []
        for i in 0..<19 { words.append("blah\(i)"); hardEvents += [ingest(words.joined(separator: " "), 3.1, 3.1 + Double(words.count) * 0.3, 10.5 + Double(i) * 0.5)] }
        hardEvents += [tick(20)]
        var timing = CommandWindow.Timing(); timing.endOfSpeech = 0.5; timing.noSpeechTimeout = 2; timing.recognizerGrace = 0
        let windows: [(String, [String], CommandWindow.Boundary, CommandWindow.Timing, [[String: Any]])] = [
            ("finalExactPresetClosesAtOnce", ride, button, .init(), [ingest("hazard",3.2,3.7,10.8),ingest("Hazard.",3.2,3.7,11,final:true),tick(20)]),
            ("volatilePresetWaitsForEndOfSpeech",ride,button,.init(),[ingest("uh hajjad",3.2,3.9,10.9),tick(12),tick(12.1)]),
            ("newWordsPushTheEndOfSpeech",ride,button,.init(),[ingest("the bridge",3.2,3.9,11),tick(12.1),ingest("the bridge is out",3.2,4.9,12.1),tick(13.2),tick(13.3)]),
            ("repeatedIdenticalResultDoesNotExtend",trek,button,.init(),[ingest("water",3.2,3.6,11),ingest("water",3.2,3.6,12),tick(12.2)]),
            ("silenceAfterCapPlusGrace",ride,button,.init(),[tick(14),tick(14.69),tick(14.7)]),
            ("hardCapWhileStillTalking",ride,button,.init(),hardEvents),
            ("freeSpeechContainingALabelIsSpeech",ride,button,.init(),[ingest("turn left at the lights",3.2,4.8,11.5,final:true),tick(12.7)]),
            ("multiWordPreset",trek,button,.init(),[ingest("Which way?",3.3,3.9,11,final:true)]),
            ("wordsBeforeTheBoundaryAreIgnored",ride,button,.init(),[["op":"ingest","now":11.0,"segment":segment(TranscriptSegment(text:"left it at home hazard",start:1,end:3.6,isFinal:false,words:[.init("left",start:1,end:1.3),.init("it",start:1.4,end:1.5),.init("at",start:1.6,end:1.7),.init("home",start:1.8,end:2.2),.init("hazard",start:3.1,end:3.6)]))],tick(12.2)]),
            ("untimedSegmentStartingBeforeBoundaryIsIgnored",ride,button,.init(),[ingest("left it at home",1,2.5,11,timed:false),tick(14.7)]),
            ("untimedSegmentAfterBoundaryCountsWhole",ride,button,.init(),[ingest("regroup",3.4,3.9,11,final:true,timed:false)]),
            ("sameBreathTimedWords",ride,wake,.init(),[["op":"ingest","now":10.2,"segment":segment(TranscriptSegment(text:"intercom hazard",start:1,end:2.3,isFinal:true,words:[.init("intercom",start:1,end:1.6),.init("hazard",start:1.7,end:2.3)]))]]),
            ("refinementRewordsTheWakeWordButTimingSurvives",ride,wake,.init(),[["op":"ingest","now":10.2,"segment":segment(TranscriptSegment(text:"inter calm hazard",start:1,end:2.3,isFinal:true,words:[.init("inter",start:1,end:1.3),.init("calm",start:1.3,end:1.6),.init("hazard",start:1.7,end:2.3)]))]]),
            ("untimedRefinementOfWakeSegmentUsesPosition",ride,wake,.init(),[ingest("intercom",1,1.6,10,timed:false),ingest("intercom right",1,2.2,10.4,timed:false),tick(11.6)]),
            ("finalSupersedesGuessesInsideIt",ride,button,.init(),[ingest("the",3.2,3.5,10.5,timed:false),ingest("bridge out",3.6,4.2,10.8,timed:false),ingest("the bridge is out",3.2,4.4,11,final:true),ingest("over there",4.6,5.2,11.4,timed:false)]),
            ("emptiedRefinementForgetsWords",ride,button,.init(),[ingest("um",3.2,3.4,10.5,timed:false),ingest("",3.2,3.4,10.7,timed:false),tick(12),tick(14.7)]),
            ("customTiming",ride,button,timing,[tick(11.9),tick(12)]),
        ]
        for (id, labels, boundary, timing, events) in windows {
            var window = CommandWindow(matcher: KeyMatcher(labels: labels),boundary:boundary,openedAt:10,timing:timing)
            var steps: [[String: Any]] = []
            for var event in events {
                let now = event["now"] as! Double
                let produced = (event["op"] as! String) == "tick" ? window.tick(now:now) : window.ingest(readSegment(event["segment"] as! [String:Any]),now:now)
                event["expect"] = ["produced":outcome(produced),"outcome":outcome(window.outcome),"heard":window.heard,"deadline":nullable(window.nextDeadline),"lastNew":nullable(window.lastNewWordsAt),"lastWordEnd":nullable(window.lastWordEnd)]
                steps.append(event)
            }
            cases.append(["kind":"window","id":id,"labels":labels,"boundary":["audioStart":boundary.audioStart,"wakeSegmentStart":nullable(boundary.wakeSegmentStart),"wordsThroughWake":boundary.wordsThroughWake],"timing":["endOfSpeech":timing.endOfSpeech,"noSpeechTimeout":timing.noSpeechTimeout,"recognizerGrace":timing.recognizerGrace,"hardCap":timing.hardCap,"boundarySlack":timing.boundarySlack,"maxExtraWords":timing.maxExtraWords],"openedAt":10.0,"events":steps])
        }
        for variant in WakeWordDetector.defaultVariants {
            var now = 0.0
            let detector = WakeWordDetector(now:{now})
            var steps: [[String:Any]] = []
            for (index,t) in [0.0,1.99,2.0,4.0].enumerated() {
                now=t
                let seg=TranscriptSegment(text:variant+" hazard",start:Double(index)*2,end:Double(index)*2+1,isFinal:index>0)
                let hit=detector.ingest(seg)
                steps.append(["op":"ingest","now":now,"segment":segment(seg),"expect":hit.map{["variant":$0.variant,"wordEnd":$0.wordEnd,"segmentStart":$0.segmentStart,"wordsThroughWake":$0.wordsThroughWake,"after":$0.after] as [String:Any]} ?? NSNull()])
            }
            cases.append(["kind":"wake","id":variant,"variants":WakeWordDetector.defaultVariants,"events":steps])
        }
        for (id,boundary,last,audioNow) in [("tail",3.0,4.4 as Double?,7.0),("cap",1.0,20.0 as Double?,20.0),("empty",3.0,nil,2.0),("negative",-2.0,nil,5.0)] {
            let range=CommandListener.clipRange(boundary:boundary,lastWordEnd:last,audioNow:audioNow)
            cases.append(["kind":"clipRange","id":id,"boundary":boundary,"lastWordEnd":nullable(last),"audioNow":audioNow,"expect":["from":range.from,"to":range.to]])
        }
        for (id,before,after,marks,segments,from,count,reset) in [
            ("wordsInsideOurAudioAreDroppedHoweverLateTheyArrive",0.25,0.25,[(true,10.0),(false,11.5)],[TranscriptSegment.timed("hazard",start:10.4,end:10.9,isFinal:true),.timed("hazard",start:11.6,end:12,isFinal:true),.timed("regroup",start:13,end:13.5,isFinal:true)],8.0,60,false),
            ("theSlackIsLongerAfterOurAudioThanBefore",0.25,0.5,[(true,10.0),(false,11.0)],[TranscriptSegment.timed("hazard",start:9.6,end:9.7,isFinal:true),.timed("hazard",start:9.7,end:9.8,isFinal:true),.timed("hazard",start:11.4,end:11.6,isFinal:true),.timed("hazard",start:11.6,end:11.9,isFinal:true)],8.0,60,false),
            ("aMixedSegmentKeepsOnlyTheRidersWords",0.1,0.1,[(true,5.0),(false,6.0)],[TranscriptSegment(text:"hazard entercom left",start:5.2,end:7.8,isFinal:true,words:[.init("hazard",start:5.2,end:5.6),.init("entercom",start:7,end:7.4),.init("left",start:7.5,end:7.8)])],4.0,40,false),
            ("anOpenIntervalCoversEverythingAfterItsStart",0.1,0.1,[(true,3.0)],[TranscriptSegment.timed("stopping",start:50,end:51,isFinal:true),.timed("stopping",start:1,end:2,isFinal:true)],0.0,60,false),
            ("aSegmentWithoutWordTimesIsJudgedWhole",0.0,0.0,[(true,2.0),(false,3.0)],[TranscriptSegment(text:"hazard",start:2.5,end:2.8,isFinal:false),TranscriptSegment(text:"hazard",start:4,end:4.3,isFinal:false)],0.0,60,false),
            ("ourAudioIsCutOutOfAWindowsClip",0.0,0.0,[(true,11.0),(false,12.0)],[],10.0,40,false),
            ("aNewPipelineStartsAFreshClock",0.0,0.0,[(true,100.0)],[TranscriptSegment.timed("hazard",start:100,end:101,isFinal:true)],99.0,40,true)
        ] {
            var timeline=OwnAudioTimeline(before:before,after:after)
            for (playing,at) in marks { timeline.mark(playing:playing,at:at) }
            if reset { timeline.reset(playingNow:false) }
            let samples=(0..<count).map(Float.init)
            cases.append(["kind":"echo","id":id,"before":before,"after":after,"marks":marks.map{["playing":$0.0,"at":$0.1] as [String:Any]},"reset":reset,"segments":segments.map{["input":segment($0),"expect":timeline.filter($0).map(segment) ?? NSNull()] as [String:Any]},"from":from,"sampleRate":10.0,"samples":samples,"expectSamples":timeline.removingOwnAudio(from:samples,startingAt:from,sampleRate:10)])
        }
        try Fixture(name:"listen",cases:cases).check()
    }
}
