package com.animeshahilya.espeakng.text;

import org.junit.BeforeClass;
import org.junit.Test;

import java.io.File;

import static org.junit.Assert.*;

/** Hindi sentences in Latin letters change; names, titles and English do not (tester report, 2026-12-22). */
public class HinglishReaderTest {

    @BeforeClass
    public static void readDataFromTheSourceTree() {
        BundledData.useDirectory(new File("data"));
    }

    @Test
    public void namesAndEnglishStayAsTheyAre() {
        for (String text : new String[] {
                "Pooja Hegde", "Neha Kakkar", "Rahul Sharma", "priya verma", "Call Priya", "Bank of Baroda",
                "Jio Hotstar", "Message from Rahul Sharma", "Missed call from Sunita Devi", "Shah Rukh Khan",
                "Lata Mangeshkar songs", "new message from kavita", "Sri Lanka tour", "Good morning Rahul",
                "Mumbai Indians won the match", "Please call me jaldi"}) {
            assertEquals(text, HinglishReader.process(text));
        }
    }

    @Test
    public void hindiSentencesChange() {
        assertEquals("मैं ऑफिस जा रहा हूं", HinglishReader.process("main office ja raha hoon"));
        assertEquals("क्या आप फ्री हो", HinglishReader.process("Kya aap free ho"));
        assertEquals("मेरा फोन खराब है", HinglishReader.process("Mera phone kharab hai"));
        assertEquals("Meeting is at 5 pm. कल मिलते हैं",
                HinglishReader.process("Meeting is at 5 pm. kal milte hain"));
    }

    @Test
    public void aNameIsReadByOneVoice() {
        // "hegde" is not in the list, so "Pooja" stays Latin beside it.
        assertEquals("Pooja Hegde कल आयेगी क्या", HinglishReader.process("Pooja Hegde kal aayegi kya"));
        assertEquals("सुनीता देवी का नंबर भेजो", HinglishReader.process("Sunita Devi ka number bhejo"));
    }
}
