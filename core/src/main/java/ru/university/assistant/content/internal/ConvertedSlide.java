package ru.university.assistant.content.internal;

public record ConvertedSlide(int index, String imageRef, String textExtract, boolean placeholder, String note) {
    public ConvertedSlide(int index, String imageRef, String textExtract, boolean placeholder) {
        this(index, imageRef, textExtract, placeholder, "");
    }
}
