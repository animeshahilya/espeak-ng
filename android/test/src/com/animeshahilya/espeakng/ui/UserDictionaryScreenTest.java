package com.animeshahilya.espeakng.ui;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class UserDictionaryScreenTest {

    @Test
    public void findsHighestGroupReference() {
        assertEquals(0, UserDictionaryScreen.highestGroupReference("plain text"));
        assertEquals(2, UserDictionaryScreen.highestGroupReference("$1 and $2"));
        assertEquals(0, UserDictionaryScreen.highestGroupReference("costs " + '\\' + "$5"));
        // Java reads "$10" as group 1 then "0" when there is one group.
        assertEquals(1, UserDictionaryScreen.highestGroupReference("$10"));
        assertEquals(0, UserDictionaryScreen.highestGroupReference("ends with $"));
    }
}
