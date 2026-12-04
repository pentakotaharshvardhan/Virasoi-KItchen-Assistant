package com.example.voice_assistant.dto.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

/** Adds several dishes in one scheduler pass, so the app speaks one coherent prompt instead of one per dish. */
public class AddDishesRequest {
    @Valid
    @NotEmpty
    private List<AddDishRequest> dishes;

    public List<AddDishRequest> getDishes() { return dishes; }
    public void setDishes(List<AddDishRequest> dishes) { this.dishes = dishes; }
}
