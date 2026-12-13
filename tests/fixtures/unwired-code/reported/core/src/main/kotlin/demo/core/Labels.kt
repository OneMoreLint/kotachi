package demo.core

// Regression (exposed corpus): an interface property whose only override is a constructor
// property is live when the override is read.
interface HasLabel {
    val label: String
}

class Labelled(override val label: String) : HasLabel
